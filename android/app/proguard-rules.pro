# App-specific R8 rules for the release (and minified) build types. Every library
# in use (Hilt, Room, WorkManager, kotlinx.serialization, Retrofit, OkHttp, Coil,
# Media3, Tink, BouncyCastle's lightweight API) ships its own consumer rules, and a
# clean build reports no missing classes, so nothing is needed here today.
#
# Add a rule only for something R8 can't see: reflection by name, or a class named in
# a string. Say why next to it, and check it with the :smoketest module
# (`./gradlew :smoketest:pixel2api30MinifiedAndroidTest`) or on a device.

# Keep file names and line numbers so Play can deobfuscate stack traces with the
# uploaded mapping.txt; only the source file *name* is replaced.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
