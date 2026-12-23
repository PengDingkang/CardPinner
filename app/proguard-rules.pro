-dontwarn io.github.libxposed.annotation.**

# LSPosed loads the entry class named in java_init.list; R8 rewrites that file if it renames the class.
-adaptresourcefilecontents META-INF/xposed/java_init.list
-keep,allowoptimization,allowobfuscation public class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}

# Keep line numbers so release stack traces in the LSPosed log can be retraced with mapping.txt.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
