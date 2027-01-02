# rocat-app ProGuard/R8 rules.
# Tambahkan aturan keep/hide di sini sesuai kebutuhan release.

# Rhino 1.7.15 memakai java.beans.* untuk JavaToJSONConverters yang tidak ada
# di Android; R8 akan menganggapnya error saat minify tanpa aturan ini.
-dontwarn java.beans.**
-dontwarn org.mozilla.javascript.**

# Rhino memanggil fungsi/metode scripting secara refleksi (invokeNamedFunction),
# pastikan entry point yang diakses dari JS tidak dihilangkan/obfuskat.
-keep class org.mozilla.javascript.** { *; }

# QuickJS (dokar3/quickjs-kt): consumer rules bawaan library sudah keep kelas
# JNI-nya; binding RoCat memakai DSL lambda + JSON string (tanpa refleksi),
# jadi tidak ada kelas aplikasi yang perlu di-keep untuk engine modern.
-keep,allowoptimization class com.dokar.quickjs.QuickJs { *; }
-keep,allowoptimization class com.dokar.quickjs.QuickJsException { *; }
-keep,allowoptimization class com.dokar.quickjs.binding.** { *; }
-dontwarn com.dokar.quickjs.**

# zstd-jni (RoCat.zlib): AAR-nya sudah membawa consumer rules (proguard.txt)
# yang di-apply AGP otomatis; aturan eksplisit ini jaga-jaga agar nama kelas/
# metode native dan field yang diakses JNI tidak pernah diobfuskasi.
-keepclasseswithmembernames,includedescriptorclasses class com.github.luben.zstd.** {
    native <methods>;
}
-keepclassmembers class com.github.luben.zstd.** {
    long nativePtr;
    int consumed;
    int produced;
    long srcPos;
    long dstPos;
}
-keep class com.github.luben.zstd.ZstdFrameProgression {
    <init>(long, long, long, long, int, int);
}
-dontwarn com.github.luben.zstd.**
