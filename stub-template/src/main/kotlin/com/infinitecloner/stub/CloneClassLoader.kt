package com.infinitecloner.stub

import dalvik.system.PathClassLoader

internal class CloneClassLoader(
    sourceDexPath: String,
    sourceLibrarySearchPath: String?,
    private val stubClassLoader: ClassLoader,
    bootClassLoader: ClassLoader,
) : PathClassLoader(sourceDexPath, sourceLibrarySearchPath, bootClassLoader) {

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (isStubOwnedClass(name)) {
            return stubClassLoader.loadClass(name)
        }
        return try {
            super.loadClass(name, resolve)
        } catch (notFound: ClassNotFoundException) {
            stubClassLoader.loadClass(name)
        }
    }

    private fun isStubOwnedClass(name: String): Boolean {
        return name.startsWith("com.infinitecloner.") ||
            name.startsWith("org.lsposed.hiddenapibypass.")
    }
}
