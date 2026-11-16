# Project-specific R8 rules. See https://developer.android.com/build/shrink-code

# CameraSettings is serialized with Gson into SharedPreferences. Its fields are also pinned with
# @SerializedName; this rule is a safety net so stored settings keep parsing across updates.
-keep class org.kutner.cameragpslink.CameraSettings { *; }

# Keep line numbers so stack traces (Play Console, DiagnosticsLog) can be retraced with mapping.txt,
# while hiding the original source file names.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
