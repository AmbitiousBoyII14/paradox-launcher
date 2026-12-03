/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.vspace

import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Safe reflection utilities for Paradox Virtual Space across Android 8-15 (API 26-35).
 */
internal object VirtualSpaceReflect {

    fun findClass(name: String, loader: ClassLoader? = null): Class<*>? = runCatching {
        if (loader != null) Class.forName(name, false, loader) else Class.forName(name)
    }.getOrNull()

    fun findField(clazz: Class<*>, fieldName: String): Field? {
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java) {
            try {
                val f = cur.getDeclaredField(fieldName)
                f.isAccessible = true
                return f
            } catch (_: NoSuchFieldException) {
                cur = cur.superclass
            }
        }
        return null
    }

    fun getField(obj: Any, fieldName: String): Any? {
        val f = findField(obj.javaClass, fieldName) ?: return null
        return runCatching { f.get(obj) }.getOrNull()
    }

    fun getStaticField(clazz: Class<*>, fieldName: String): Any? {
        val f = findField(clazz, fieldName) ?: return null
        return runCatching { f.get(null) }.getOrNull()
    }

    fun setField(obj: Any, fieldName: String, value: Any?): Boolean {
        val f = findField(obj.javaClass, fieldName) ?: return false
        return runCatching {
            f.set(obj, value)
            true
        }.getOrDefault(false)
    }

    fun setStaticField(clazz: Class<*>, fieldName: String, value: Any?): Boolean {
        val f = findField(clazz, fieldName) ?: return false
        return runCatching {
            f.set(null, value)
            true
        }.getOrDefault(false)
    }

    fun findMethod(clazz: Class<*>, name: String, vararg paramTypes: Class<*>): Method? {
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java) {
            try {
                val m = cur.getDeclaredMethod(name, *paramTypes)
                m.isAccessible = true
                return m
            } catch (_: NoSuchMethodException) {
                cur = cur.superclass
            }
        }
        return null
    }

    fun findMethodByName(clazz: Class<*>, name: String, argCount: Int? = null): Method? {
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java) {
            val match = cur.declaredMethods.firstOrNull {
                it.name == name && (argCount == null || it.parameterTypes.size == argCount)
            }
            if (match != null) {
                match.isAccessible = true
                return match
            }
            cur = cur.superclass
        }
        return null
    }

    fun invoke(obj: Any?, method: Method?, vararg args: Any?): Any? {
        if (method == null) return null
        method.isAccessible = true
        return method.invoke(obj, *args)
    }
}
