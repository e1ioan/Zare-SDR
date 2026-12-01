# SGP4/SDP4 is the only Orekit entry point. Do not keep the full org.orekit tree.
-keep,allowoptimization class org.orekit.propagation.analytical.tle.TLE { *; }
-keep,allowoptimization class org.orekit.propagation.analytical.tle.TLEPropagator { *; }
-keep,allowoptimization class org.orekit.propagation.analytical.tle.SGP4 { *; }
-keep,allowoptimization class org.orekit.propagation.analytical.tle.DeepSDP4 { *; }
# Orekit's localized exceptions use resource bundles; preserve enum/message names.
-keep,allowoptimization class org.orekit.errors.OrekitMessages { *; }
-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,AnnotationDefault
# Existing Gson persistence is field-name based (including older installed data).
# Preserve model fields/no-arg constructors, while allowing unrelated classes/code to shrink.
-keepclassmembers class dev.carpathian.sdr.** {
    <fields>;
    <init>();
}
-keepclassmembers enum dev.carpathian.sdr.** { *; }
# C++ JNI entry symbols use Java class/method names.
-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }
# adsb_frontend.cpp resolves this private callback with GetMethodID("accept", "([BJJ)Z").
# There are no Java call sites, so native-entry rules alone do not retain it.
-keepclassmembers class dev.carpathian.sdr.core.decoders.adsb.NativeAdsbFrontend {
    boolean accept(byte[], long, long);
}
# Orekit also contains a javac-only compiler plugin. Android never loads it. Its
# service descriptor is excluded, and checkdiscard proves it does not enter the APK.
-dontwarn com.sun.source.util.Plugin
-dontwarn com.sun.source.util.TaskListener
-checkdiscard class org.orekit.compiler.plugin.**
