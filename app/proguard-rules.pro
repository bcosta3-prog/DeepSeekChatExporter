# DeepSeek Chat Exporter - ProGuard Rules

# Essential for WebView and JS interaction
-keepattributes JavascriptInterface
-keepattributes *Annotation*
-keepattributes Signature
-keepattributes SourceFile,LineNumberTable

# Preserve your data classes used with JSON
-keep class com.deepseek.exporter.** { *; }

# Keep Android classes
-keep class androidx.appcompat.** { *; }
-keep class com.google.android.material.** { *; }

# Keep ViewBinding classes
-keep class com.deepseek.exporter.databinding.** { *; }

# Prevent shrinking of important platform classes
-keep class android.webkit.** { *; }
-keep class android.print.** { *; }

# Optimization settings for security
-repackageclasses ''
-allowaccessmodification
-dontwarn androidx.**
