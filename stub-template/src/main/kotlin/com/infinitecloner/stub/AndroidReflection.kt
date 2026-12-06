package com.infinitecloner.stub

import java.lang.reflect.Field
import java.lang.reflect.Method

internal object AndroidReflection {
    fun findField(clazz: Class<*>, name: String): Field? {
        var current: Class<*>? = clazz
        while (current != null) {
            try {
                return current.getDeclaredField(name).apply { isAccessible = true }
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            }
        }
        return null
    }

    fun getFieldValue(target: Any?, name: String): Any? {
        if (target == null) return null
        return findField(target.javaClass, name)?.get(target)
    }

    fun setFieldValue(target: Any?, name: String, value: Any?): Boolean {
        if (target == null) return false
        val field = findField(target.javaClass, name) ?: return false
        field.set(target, value)
        return true
    }

    fun findMethod(clazz: Class<*>, name: String, vararg paramTypes: Class<*>): Method? {
        var current: Class<*>? = clazz
        while (current != null) {
            try {
                return current.getDeclaredMethod(name, *paramTypes).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                current = current.superclass
            }
        }
        return null
    }
}
