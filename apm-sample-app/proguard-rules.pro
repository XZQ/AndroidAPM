# Sample app release rules. SDK consumer rules ship inside each AAR and are applied automatically.

# Keep sample scenario entry points addressable from adb/am for manual device verification.
-keep class com.apm.sample.MainActivity { *; }
-keep class com.apm.sample.LeakActivity { *; }
