# keep line numbers in crash reports
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# started by root through app_process (ChgCtl's status-bar icon), not through the manifest
-keep class io.github.capsopasme.assistant.root.IconTool {
    public static void main(java.lang.String[]);
}
-keep class io.github.capsopasme.assistant.root.NotifyTool {
    public static void main(java.lang.String[]);
}
-keep class io.github.capsopasme.assistant.root.MediaTool {
    public static void main(java.lang.String[]);
}

# the native OCR core is bound by JNI names
-keepclasseswithmembernames class io.github.capsopasme.assistant.ocr.OcrNative { native <methods>; }
-keep class io.github.capsopasme.assistant.ocr.OcrNative { *; }

# live captions: the root audio capture, started through app_process
-keep class io.github.capsopasme.assistant.root.CaptureTool {
    public static void main(java.lang.String[]);
}

# the native translator (libmtcore.so) is bound by JNI names and calls the partial listener back
-keepclasseswithmembernames class io.github.capsopasme.assistant.translate.MtNative { native <methods>; }
-keep class io.github.capsopasme.assistant.translate.MtNative { *; }
-keep interface io.github.capsopasme.assistant.translate.MtNative$PartialListener { *; }
-keep class * implements io.github.capsopasme.assistant.translate.MtNative$PartialListener {
    public void onPartial(java.lang.String);
}
