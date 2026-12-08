#!/usr/bin/env python3
"""Fail when compiled JVM code calls a platform API that Android lacks at the app's minSdk.

Android lint's NewApi check reads only Android modules, so :core and the vendored Kotlin builds, which are plain
JVM modules, can call a Java method that older Android lacks and still pass every test on a desktop JDK (#288).
This reads every class file in the checked jars, takes each class, method and field it references, and looks it up
in the SDK's api-versions.xml, the database lint uses. It reports a reference to:

- a platform class or member added after minSdk, or removed at any level the app runs on;
- a member reached through a project or library class that inherits it from the platform;
- a class under java/, javax/, jdk/ or sun/ that neither Android nor the app's own classpath has.

Every reference in the constant pool counts, whether or not it runs, since these modules have no SDK_INT checks
to guard one. It is stricter than lint in one way: D8 backports some newer library methods, such as List.of, to
older Android, and this does not know which. Such a call fails here though it would run.

Usage: check-api-level.py MIN_SDK API_VERSIONS_XML CHECKED... [--classpath JAR...]
The checked jars are scanned; the classpath jars only supply supertypes and the classes they define.
"""

import struct
import sys
import xml.etree.ElementTree as ElementTree
import zipfile
from pathlib import Path

# D8 rewrites these bootstrap methods away (lambdas, string concatenation, records), so a reference to them in
# class files never reaches the device.
DESUGARED = {
    "java/lang/invoke/LambdaMetafactory",
    "java/lang/invoke/StringConcatFactory",
    "java/lang/runtime/ObjectMethods",
}
# A call site gives these methods its own descriptor, so they are matched by name (JVMS §2.9.3).
SIGNATURE_POLYMORPHIC = {"java/lang/invoke/MethodHandle", "java/lang/invoke/VarHandle"}
PLATFORM_PREFIXES = ("java/", "javax/", "jdk/", "sun/")
NEVER = float("inf")
MISSING = object()


def merge(spans):
    """Joins [added, removed) level spans that touch or overlap into the fewest spans, earliest first."""
    joined = []
    for start, end in sorted(spans):
        if joined and start <= joined[-1][1]:
            joined[-1] = (joined[-1][0], max(joined[-1][1], end))
        else:
            joined.append((start, end))
    return joined


def within(spans, start, end):
    """The parts of the spans that fall in [start, end)."""
    return [(max(s, start), min(e, end)) for s, e in spans if max(s, start) < min(e, end)]


def verdict(spans, min_sdk):
    """Why the spans fail to cover every level from min_sdk up, or None where they do."""
    here = next(((s, e) for s, e in spans if s <= min_sdk < e), None)
    if here is None:
        later = [s for s, _ in spans if s > min_sdk]
        if later:
            return f"added in API {min(later):g}"
        ended = [e for _, e in spans]
        return f"removed in API {max(ended):g}" if ended else "which Android does not have"
    return f"removed in API {here[1]:g}" if here[1] != NEVER else None


def level(text):
    """An API level as the database writes it: "26", or "37.0" for a level with a minor release."""
    return float(text) if text is not None else None


class Api:
    def __init__(self, path):
        self.classes = {}
        for node in ElementTree.parse(path).getroot().iter("class"):
            since = level(node.get("since", "1"))

            def members(tag):
                return {m.get("name"): (level(m.get("since")) or since, level(m.get("removed"))) for m in node.iter(tag)}

            self.classes[node.get("name")] = {
                "since": since,
                "removed": level(node.get("removed")),
                "supers": [(s.get("name"), level(s.get("since")) or since, level(s.get("removed")))
                           for s in node if s.tag in ("extends", "implements")],
                "methods": members("method"),
                "fields": members("field"),
            }
        if "java/lang/Object" not in self.classes:
            raise ValueError(f"{path} lists no java/lang/Object; is it an api-versions.xml?")

    def member(self, owner, kind, name, seen=frozenset()):
        """The [added, removed) level spans in which the owner has a member, itself or through its supertypes, or
        None where none has it.

        Reached through a supertype, a member is there while both it and the link to that supertype are; where a
        link was replaced by another, the spans of both paths join.
        """
        if owner in seen or owner not in self.classes:
            return None
        known = self.classes[owner]
        found = known[kind].get(name)
        if found is None and owner in SIGNATURE_POLYMORPHIC and kind == "methods":
            # Only invoke, invokeExact and the VarHandle access modes are signature-polymorphic; the database lists
            # them taking Object[].
            bare = name.split("(")[0] + "([Ljava/lang/Object;)"
            found = next((v for k, v in known[kind].items() if k.startswith(bare)), None)
        if found is not None:
            return [(found[0], found[1] or NEVER)]
        spans, reached = [], False
        for parent, since, removed in known["supers"]:
            inherited = self.member(parent, kind, name, seen | {owner})
            if inherited is not None:
                reached = True
                spans += within(inherited, since, removed or NEVER)
        return merge(spans) if reached else None


def descriptor_types(descriptor):
    """The class names an array, field or method descriptor names, element types of arrays included."""
    names, i = [], 0
    while i < len(descriptor):
        if descriptor[i] == "L":
            end = descriptor.index(";", i)
            names.append(descriptor[i + 1:end])
            i = end
        i += 1
    return names


class ClassFile:
    def __init__(self, data):
        count = struct.unpack_from(">H", data, 8)[0]
        entries = [None] * count
        offset, index = 10, 1
        while index < count:
            tag = data[offset]
            if tag == 1:
                length = struct.unpack_from(">H", data, offset + 1)[0]
                entries[index] = ("utf8", data[offset + 3:offset + 3 + length].decode("utf-8", "replace"))
                offset += 3 + length
            elif tag in (3, 4):
                offset += 5
            elif tag in (5, 6):
                offset += 9
                index += 1
            elif tag in (7, 8, 16, 19, 20):
                entries[index] = ("class", struct.unpack_from(">H", data, offset + 1)[0]) if tag == 7 else None
                offset += 3
            elif tag in (9, 10, 11, 12, 17, 18):
                first, second = struct.unpack_from(">HH", data, offset + 1)
                kind = {9: "field", 10: "method", 11: "method", 12: "nameandtype"}.get(tag)
                entries[index] = (kind, first, second) if kind else None
                offset += 5
            elif tag == 15:
                offset += 4
            else:
                raise ValueError(f"Unknown constant pool tag {tag}")
            index += 1

        def utf8(i):
            return entries[i][1]

        def class_name(i):
            return utf8(entries[i][1])

        _, this_class, super_class, interface_count = struct.unpack_from(">HHHH", data, offset)
        self.name = class_name(this_class)
        self.supers = ([class_name(super_class)] if super_class else []) + [
            class_name(struct.unpack_from(">H", data, offset + 8 + 2 * i)[0]) for i in range(interface_count)]
        offset += 8 + 2 * interface_count
        # The members this class declares itself: a call on one stops here, whatever a supertype has.
        self.declared = {"fields": set(), "methods": set()}
        self.references = []
        for kind in ("fields", "methods"):
            member_count = struct.unpack_from(">H", data, offset)[0]
            offset += 2
            for _ in range(member_count):
                _, name, descriptor, attribute_count = struct.unpack_from(">HHHH", data, offset)
                offset += 8
                for _ in range(attribute_count):
                    offset += 6 + struct.unpack_from(">I", data, offset + 2)[0]
                self.declared[kind].add(utf8(name) + (utf8(descriptor) if kind == "methods" else ""))
                for named in descriptor_types(utf8(descriptor)):
                    self.references.append(("class", named, None))
        for entry in entries:
            if entry is None:
                continue
            if entry[0] == "class":
                name = utf8(entry[1])
                for element in (descriptor_types(name) if name.startswith("[") else [name]):
                    self.references.append(("class", element, None))
            elif entry[0] in ("method", "field"):
                owner = class_name(entry[1])
                _, name, descriptor = entries[entry[2]]
                descriptor = utf8(descriptor)
                member = utf8(name) + descriptor if entry[0] == "method" else utf8(name)
                if owner.startswith("["):
                    # A call on an array, such as clone(), is a call on java/lang/Object.
                    owner = "java/lang/Object"
                self.references.append((entry[0], owner, member))
                for named in descriptor_types(descriptor):
                    self.references.append(("class", named, None))


def class_files(path):
    path = Path(path)
    if path.is_dir():
        for file in sorted(path.rglob("*.class")):
            yield str(file), file.read_bytes()
    elif path.suffix == ".jar" and path.is_file():
        with zipfile.ZipFile(path) as jar:
            for name in sorted(jar.namelist()):
                if name.endswith(".class") and not name.startswith("META-INF/") and not name.endswith("module-info.class"):
                    yield f"{path.name}!{name}", jar.read(name)
    else:
        raise FileNotFoundError(f"{path} is not a jar or a directory")


def check(min_sdk, api, checked, classpath=()):
    """(classes scanned, problems). Every checked path must hold at least one class."""
    scanned = {}
    hierarchy = {}
    declared = {}
    for path in list(checked) + list(classpath):
        found = 0
        for where, data in class_files(path):
            found += 1
            parsed = ClassFile(data)
            hierarchy.setdefault(parsed.name, parsed.supers)
            declared.setdefault(parsed.name, parsed.declared)
            if path in checked:
                scanned[where] = parsed
        if path in checked and found == 0:
            raise FileNotFoundError(f"{path} holds no class files")

    def resolve(owner, kind, member, seen=frozenset()):
        """The platform's level spans for a member, through the app's own classes to the platform's.

        None where an app or library class declares it or a supertype is unknown; MISSING where every path ends at
        platform classes that lack it. The superclass comes first, as on the JVM: where its chain declares the
        member in app code, no interface's version runs.
        """
        if owner in api.classes:
            return api.member(owner, kind, member) or MISSING
        if owner in seen or owner not in hierarchy or member in declared[owner][kind]:
            return None
        results = [resolve(parent, kind, member, seen | {owner}) for parent in hierarchy[owner]]
        if results and results[0] is None and hierarchy[owner][0] in hierarchy:
            return None
        spans = [span for r in results if r not in (None, MISSING) for span in r]
        if spans:
            return merge(spans)
        return MISSING if results and None not in results else None

    def platform_missing(owner):
        return owner.startswith(PLATFORM_PREFIXES) and owner not in api.classes and owner not in hierarchy

    problems = set()
    for where, parsed in scanned.items():
        for kind, owner, member in parsed.references:
            if owner in DESUGARED:
                continue
            what = owner if kind == "class" else f"{owner}.{member}"
            if platform_missing(owner):
                problems.add(f"{parsed.name} ({where}) uses {what}, a class Android does not have")
                continue
            if kind == "class":
                if owner not in api.classes:
                    continue
                known = api.classes[owner]
                spans = [(known["since"], known["removed"] or NEVER)]
            else:
                found = resolve(owner, kind + "s", member)
                if found is MISSING:
                    problems.add(f"{parsed.name} ({where}) uses {what}, which Android does not have")
                    continue
                if found is None:
                    continue
                spans = within(found, 0, api.classes.get(owner, {}).get("removed") or NEVER)
            reason = verdict(spans, min_sdk)
            if reason:
                problems.add(f"{parsed.name} ({where}) uses {what}, {reason}")
    return len(scanned), sorted(problems)


def main(arguments):
    if "--classpath" in arguments:
        split = arguments.index("--classpath")
        arguments, classpath = arguments[:split], arguments[split + 1:]
    else:
        classpath = []
    if len(arguments) < 3:
        print(__doc__.strip().splitlines()[-2], file=sys.stderr)
        return 2
    min_sdk, api = int(arguments[0]), Api(arguments[1])
    scanned, problems = check(min_sdk, api, arguments[2:], classpath)
    if problems:
        print(f"{len(problems)} references need a newer Android than API {min_sdk}, or one Android lacks:", file=sys.stderr)
        for problem in problems:
            print(f"  {problem}", file=sys.stderr)
        return 1
    print(f"Checked {scanned} class files against API {min_sdk}.")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
