"""Tests for check-api-level.py: compiles small Java classes and checks them against the SDK's API database."""

import importlib.util
import os
import re
import subprocess
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("check_api_level", HERE / "check-api-level.py")
checker = importlib.util.module_from_spec(spec)
spec.loader.exec_module(checker)


def api_database():
    for variable in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        if os.environ.get(variable):
            root = Path(os.environ[variable])
            break
    else:
        root = Path.home() / "Library/Android/sdk"
    # The platform the Gradle task reads: compileSdk's, not a preview that happens to sort last.
    gradle = (HERE.parent / "app/build.gradle.kts").read_text()
    compile_sdk = re.search(r"compileSdk = (\d+)", gradle).group(1)
    database = root / f"platforms/android-{compile_sdk}.0/data/api-versions.xml"
    return database if database.is_file() else None


DATABASE = api_database()


@unittest.skipIf(DATABASE is None, "No Android SDK platform with an API database")
class CheckApiLevelTest(unittest.TestCase):
    api = checker.Api(DATABASE) if DATABASE else None

    def problems(self, **sources):
        """Compiles each source, named by its class, and returns the problems found at API 26."""
        with tempfile.TemporaryDirectory() as root:
            out = Path(root, "classes")
            files = []
            for name, body in sources.items():
                file = Path(root, f"{name}.java")
                file.write_text(textwrap.dedent(body))
                files.append(str(file))
            subprocess.run(["javac", "--release", "17", "-d", str(out), *files], check=True, capture_output=True)
            scanned, problems = checker.check(26, self.api, [str(out)])
            self.assertEqual(len(sources), scanned)
            return problems

    def assertFlags(self, fragment, problems):
        self.assertTrue(any(fragment in p for p in problems), f"{fragment!r} not in {problems}")

    def test_a_call_added_after_the_minimum_fails(self):
        # The call behind #288.
        problems = self.problems(Gate="""
            class Gate { long seconds(java.time.Duration d) { return d.toSeconds(); } }
        """)
        self.assertFlags("java/time/Duration.toSeconds()J, added in API 31", problems)

    def test_calls_the_minimum_has_pass(self):
        self.assertEqual([], self.problems(Old="""
            import java.util.*;
            class Old {
                long ok(java.time.Duration d) { return d.getSeconds() + new ArrayList<String>(Collections.emptyList()).size(); }
                Runnable lambda() { return () -> System.out.println("x" + 1); }
            }
        """))

    def test_a_newer_inherited_method_called_through_a_project_class_fails(self):
        problems = self.problems(LocalList="""
            class LocalList extends java.util.ArrayList<String> {
                Object[] all() { return toArray(String[]::new); }
            }
        """)
        self.assertFlags("LocalList.toArray(Ljava/util/function/IntFunction;)[Ljava/lang/Object;, added in API 33", problems)

    def test_a_project_class_declaring_the_member_itself_passes(self):
        self.assertEqual([], self.problems(Own="""
            class Own extends java.util.ArrayList<String> {
                @Override public <T> T[] toArray(java.util.function.IntFunction<T[]> make) { return make.apply(0); }
                Object[] all() { return toArray(String[]::new); }
            }
        """))

    def test_a_class_android_does_not_have_fails(self):
        problems = self.problems(Http="""
            class Http { Object client() { return java.net.http.HttpClient.newHttpClient(); } }
        """)
        self.assertFlags("java/net/http/HttpClient, a class Android does not have", problems)

    def test_a_newer_class_named_only_by_an_array_or_a_signature_fails(self):
        problems = self.problems(Hex="""
            class Hex {
                Object grid() { return new java.util.HexFormat[1][1]; }
                java.util.HexFormat field;
            }
        """)
        self.assertFlags("java/util/HexFormat, added in API 34", problems)

    def test_a_signature_polymorphic_call_matches_by_name(self):
        self.assertEqual([], self.problems(Handle="""
            class Handle {
                int call(java.lang.invoke.MethodHandle h) throws Throwable { return (int) h.invokeExact(7); }
            }
        """))

    def test_a_member_android_lacks_called_through_a_project_class_fails(self):
        problems = self.problems(Proc="""
            abstract class Proc extends java.lang.Process { long id() { return pid(); } }
        """)
        self.assertFlags("Proc.pid()J, which Android does not have", problems)

    def test_a_superclass_declaring_the_member_wins_over_an_interface(self):
        # Base.isEmpty runs, not CharSequence.isEmpty (API 35).
        self.assertEqual([], self.problems(Base="""
            class Base { public boolean isEmpty() { return true; } }
        """, Sub="""
            class Sub extends Base implements CharSequence {
                public int length() { return 0; }
                public char charAt(int i) { return 'x'; }
                public CharSequence subSequence(int a, int b) { return this; }
                boolean empty() { return isEmpty(); }
            }
        """))

    def test_an_app_interface_declaring_the_member_leaves_it_unjudged(self):
        self.assertEqual([], self.problems(Unknown="""
            abstract class Unknown extends java.lang.Process implements Other { long id() { return pid(); } }
        """, Other="""
            interface Other { long pid(); }
        """))

    def test_an_exact_overload_wins_over_a_name_match(self):
        self.assertEqual([], self.problems(Collect="""
            class Collect {
                Object c(java.lang.invoke.MethodHandle h) { return h.asCollector(Object[].class, 2); }
            }
        """))

    def test_every_checked_path_must_hold_classes(self):
        with tempfile.TemporaryDirectory() as empty:
            with self.assertRaises(FileNotFoundError):
                checker.check(26, self.api, [empty])
            with self.assertRaises(FileNotFoundError):
                checker.check(26, self.api, [str(Path(empty, "missing.jar"))])


class ApiDatabaseTest(unittest.TestCase):
    def database(self, body):
        file = tempfile.NamedTemporaryFile("w", suffix=".xml", delete=False)
        file.write(f'<api version="3"><class name="java/lang/Object" since="1"/>{body}</api>')
        file.close()
        self.addCleanup(os.unlink, file.name)
        return checker.Api(file.name)

    def test_a_member_reached_through_a_newer_link_is_there_from_the_link(self):
        api = self.database("""
            <class name="p/Base" since="1"><method name="run()V"/></class>
            <class name="p/Leaf" since="1"><implements name="p/Base" since="30"/></class>
        """)
        self.assertEqual([(30, checker.NEVER)], api.member("p/Leaf", "methods", "run()V"))

    def test_a_link_replaced_after_the_minimum_keeps_the_member(self):
        api = self.database("""
            <class name="p/Base" since="1"><method name="run()V"/></class>
            <class name="p/Mid" since="33"><extends name="p/Base"/></class>
            <class name="p/Leaf" since="1"><extends name="p/Base" removed="33"/><extends name="p/Mid" since="33"/></class>
        """)
        spans = api.member("p/Leaf", "methods", "run()V")
        self.assertEqual([(1, checker.NEVER)], spans)
        self.assertIsNone(checker.verdict(spans, 26))

    def test_removed_members_carry_their_level(self):
        api = self.database("""<class name="p/Old" since="1"><method name="gone()V" removed="29"/></class>""")
        spans = api.member("p/Old", "methods", "gone()V")
        self.assertEqual([(1, 29)], spans)
        self.assertEqual("removed in API 29", checker.verdict(spans, 26))

    def test_a_file_without_java_lang_object_is_refused(self):
        file = tempfile.NamedTemporaryFile("w", suffix=".xml", delete=False)
        file.write("<api/>")
        file.close()
        self.addCleanup(os.unlink, file.name)
        with self.assertRaises(ValueError):
            checker.Api(file.name)


if __name__ == "__main__":
    unittest.main()
