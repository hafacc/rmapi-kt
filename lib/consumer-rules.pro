# JNA reaches its own classes from native code and by reflection.
-keep class com.sun.jna.** { *; }
-dontwarn java.awt.**

# What JNA reads of the bindings by reflection, and so what may not be renamed or removed:
# a structure's fields, by name and in the order its annotation gives,
-keepattributes RuntimeVisibleAnnotations
-keep class * extends com.sun.jna.Structure { *; }
# a callback's one method, which native code calls,
-keep class * implements com.sun.jna.Callback { *; }
# and the native methods of the two objects it registers by name.
-keep class cc.hafa.rmapikt.ffi.UniffiLib { native <methods>; }
-keep class cc.hafa.rmapikt.ffi.IntegrityCheckingUniffiLib { native <methods>; }
