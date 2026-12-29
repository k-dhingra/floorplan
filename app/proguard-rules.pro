# The live-update client finds its logger, its messages and its connections by name.
-keep class org.eclipse.paho.client.mqttv3.** { *; }
-dontwarn org.eclipse.paho.**
# Readable crash reports.
-keepattributes SourceFile,LineNumberTable
-dontobfuscate
