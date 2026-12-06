package com.infinitecloner.core.runtime

internal object PathRedirectionPolicy {
    fun nativeRules(context: CloneStoragePolicyContext): List<NativePathRedirectRule> {
        val src = context.sourcePackageName
        val dst = context.clonePackageName
        val uid = context.userId
        return listOf(
            // Internal private storage
            NativePathRedirectRule("/data/data/$src", "/data/data/$dst"),
            NativePathRedirectRule("/data/user/$uid/$src", "/data/user/$uid/$dst"),
            NativePathRedirectRule("/data/user_de/$uid/$src", "/data/user_de/$uid/$dst"),
            // External app-specific storage (data / obb / media across standard Android mount aliases)
            NativePathRedirectRule("/storage/emulated/$uid/Android/data/$src", "/storage/emulated/$uid/Android/data/$dst"),
            NativePathRedirectRule("/storage/emulated/$uid/Android/obb/$src", "/storage/emulated/$uid/Android/obb/$dst"),
            NativePathRedirectRule("/storage/emulated/$uid/Android/media/$src", "/storage/emulated/$uid/Android/media/$dst"),
            NativePathRedirectRule("/sdcard/Android/data/$src", "/sdcard/Android/data/$dst"),
            NativePathRedirectRule("/sdcard/Android/obb/$src", "/sdcard/Android/obb/$dst"),
            NativePathRedirectRule("/sdcard/Android/media/$src", "/sdcard/Android/media/$dst"),
            NativePathRedirectRule("/storage/self/primary/Android/data/$src", "/storage/self/primary/Android/data/$dst"),
            NativePathRedirectRule("/storage/self/primary/Android/obb/$src", "/storage/self/primary/Android/obb/$dst"),
            NativePathRedirectRule("/storage/self/primary/Android/media/$src", "/storage/self/primary/Android/media/$dst"),
            NativePathRedirectRule("/mnt/user/$uid/emulated/$uid/Android/data/$src", "/mnt/user/$uid/emulated/$uid/Android/data/$dst"),
            NativePathRedirectRule("/mnt/user/$uid/emulated/$uid/Android/obb/$src", "/mnt/user/$uid/emulated/$uid/Android/obb/$dst"),
            NativePathRedirectRule("/mnt/user/$uid/emulated/$uid/Android/media/$src", "/mnt/user/$uid/emulated/$uid/Android/media/$dst"),
        )
    }

    fun resolve(path: String, context: CloneStoragePolicyContext): PathResolution {
        if (path.isEmpty() || !path.startsWith("/")) {
            return PathResolution(path, path, PathAccessMode.SHARED_PASSTHROUGH)
        }

        val normalized = normalizePosixPath(path)

        // 1. Unmodified genuine source APK & native libs stay read-only passthrough
        if (isSourceInstallPath(normalized, context.sourcePackageName)) {
            return PathResolution(path, path, PathAccessMode.READ_ONLY_PASSTHROUGH)
        }

        val rules = nativeRules(context)

        // 2. Clone's own isolated paths are already isolated (idempotent)
        for (rule in rules) {
            if (matchesPathPrefix(normalized, rule.targetPrefix)) {
                return PathResolution(path, normalized, PathAccessMode.ALREADY_ISOLATED)
            }
        }

        // 3. Source app's internal or external app-private storage -> redirect to clone
        for (rule in rules) {
            if (matchesPathPrefix(normalized, rule.sourcePrefix)) {
                val suffix = normalized.substring(rule.sourcePrefix.length)
                return PathResolution(
                    originalPath = path,
                    resolvedPath = rule.targetPrefix + suffix,
                    mode = PathAccessMode.ISOLATED_REDIRECT,
                )
            }
        }

        // 4. Everything else (public gallery, Downloads, SAF, system libs, etc.) passes through
        return PathResolution(path, path, PathAccessMode.SHARED_PASSTHROUGH)
    }

    private fun isSourceInstallPath(normalized: String, sourcePackageName: String): Boolean {
        if (normalized.startsWith("/data/app/")) {
            // Android 11+ format: /data/app/~~<rand>/<pkg>-<rand>/base.apk or /data/app/<pkg>-.../base.apk
            return normalized.contains("/$sourcePackageName-") ||
                normalized.contains("/$sourcePackageName/") ||
                normalized.endsWith("/$sourcePackageName")
        }
        return false
    }

    private fun matchesPathPrefix(path: String, prefix: String): Boolean {
        if (!path.startsWith(prefix)) return false
        return path.length == prefix.length || path[prefix.length] == '/'
    }

    internal fun normalizePosixPath(raw: String): String {
        val parts = ArrayDeque<String>()
        for (segment in raw.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeLast()
                else -> parts.addLast(segment)
            }
        }
        return if (parts.isEmpty()) "/" else "/" + parts.joinToString("/")
    }
}
