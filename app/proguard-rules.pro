# Release 构建当前关闭了 minifyEnabled（原因见 app/build.gradle）：
# kxml2 与 Android 内置的 org.xmlpull 冲突，R8 无法处理。
# 重新开启 R8 之前，需要替换 pdfbox-android 或从 kxml2 中剥离 org.xmlpull 类。

# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
-renamesourcefileattribute Proguard

-dontwarn com.jeremyliao.liveeventbus.**
-keep class com.jeremyliao.liveeventbus.** { *; }
-keep class androidx.lifecycle.** { *; }
-keep class androidx.arch.core.** { *; }
# 不混淆所有类
-keep class * { *; }

# 只对 com.example.myapp 下的类进行混淆
-keep class !com.gorden.dayexam.** { *; }
