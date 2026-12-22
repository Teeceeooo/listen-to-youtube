# Keep stack traces readable: "Copy details" is the bug report when YouTube changes something.
-dontobfuscate

# NewPipeExtractor (rules from NewPipe's own app)
-keep class org.schabi.newpipe.extractor.timeago.patterns.** { *; }

# Rhino runs the YouTube player's JavaScript
-keep class org.mozilla.javascript.** { *; }
-keep class org.mozilla.classfile.ClassFileWriter
-dontwarn org.mozilla.javascript.JavaToJSONConverters
-dontwarn org.mozilla.javascript.tools.**
-dontwarn javax.script.**
-dontwarn jdk.dynalink.**

# Protobuf-lite reads its fields by reflection
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite {
    <fields>;
}
