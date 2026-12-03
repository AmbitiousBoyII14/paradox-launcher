package com.paradox.guest;

import dalvik.system.PathClassLoader;

/**
 * Child-first DEX ClassLoader for Android 14 dalvikvm64.
 *
 * Host Android 14 boot.art contains uninitialized android.* framework classes
 * backed by host libandroid_runtime.so JNI. This loader intercepts android.*
 * class lookups and serves Paradox VM's clean-room zero-JNI Activity/View
 * framework (/system/framework/paradox_android_fw.jar) FIRST before delegating
 * core java.* / dalvik.* classes to the boot ClassLoader.
 */
public final class FrameworkDexLoader extends PathClassLoader {

    public FrameworkDexLoader(String fwJarPath, ClassLoader parent) {
        super(fwJarPath, parent);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        if (name.startsWith("java.")
            || name.startsWith("javax.")
            || name.startsWith("dalvik.")
            || name.startsWith("sun.")
            || name.startsWith("libcore.")
            || name.startsWith("org.json.")
            || name.startsWith("com.paradox.guest.")) {
            return super.loadClass(name, resolve);
        }
        Class<?> c = findLoadedClass(name);
        if (c == null) {
            try {
                c = findClass(name);
            } catch (ClassNotFoundException ignored) {
                c = super.loadClass(name, resolve);
            }
        }
        if (resolve) {
            resolveClass(c);
        }
        return c;
    }
}
