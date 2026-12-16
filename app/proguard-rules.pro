# scripts/check-apk.py looks for this class by name to tell that :core's test fixtures were packaged. Without the rule
# R8 would rename it, or drop it when nothing calls it, and the check would pass a build that carries fixture code.
-keep class io.openwaters.slackwater.android.core.FixtureSmoke
