# JNI：SdrNative 的 external 方法与 native 实现按名字绑定，不能被 R8 改名或裁掉。
-keep class cn.pokebox.droidsdr.core.SdrNative { *; }
-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }

# BuildConfig 由 R8 正常裁剪，但 AMAP_* 常量在界面里读，保留字段名便于排查
-keepclassmembers class cn.pokebox.droidsdr.BuildConfig { public static <fields>; }

-dontwarn kotlinx.**

# ---- 高德地图 SDK ----
# 这几条不能省，也推断不出来：
# 1) SDK 内部大量 Class.forName / 反射拿自己的类，类名一改就 NoClassDefFoundError；
# 2) libAMapSDK_MAP_v11_3_100.so 是 JNI，native 侧按**字符串类名 + 方法名**回调 Java，
#    混淆后 native 找不到目标，表现就是 new MapView() / 地图初始化时直接崩。
# 只在 release 生效：debug 不混淆，所以之前一直没暴露。
-keep class com.amap.api.** { *; }
-keep class com.autonavi.** { *; }
-keep class com.loc.** { *; }
-dontwarn com.amap.api.**
-dontwarn com.autonavi.**
-dontwarn com.loc.**
# 高德定位 SDK 里引用了没随包发布的 GnssSoftLocator（只有部分机型/版本用到），
# 这些类永远不会被走到，直接放行，否则 R8 会因为"缺失类"直接失败。
-dontwarn com.amap.**
