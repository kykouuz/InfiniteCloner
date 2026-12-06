package com.infinitecloner.core.runtime

internal object DualFaceIdentityPolicy {
    private val PACKAGE_MANAGER_SOURCE_QUERY_METHODS = setOf(
        "getPackageInfo",
        "getPackageInfoVersioned",
        "getApplicationInfo",
        "getPackageArchiveInfo",
        "getInstallerPackageName",
        "getInstallSourceInfo",
        "getSigningDetails",
        "hasSigningCertificate",
        "hasSigningCertificateByUid",
        "checkSignatures",
        "checkUidSignatures",
        "getPackagesForUid",
        "getNameForUid",
        "getActivityInfo",
        "getServiceInfo",
        "getReceiverInfo",
        "getProviderInfo",
    )

    fun resolvePackageInfoQuery(
        queriedPackageName: String,
        context: CloneIdentityContext,
    ): PackageQueryResolution {
        return if (queriedPackageName == context.sourcePackageName || queriedPackageName == context.clonePackageName) {
            PackageQueryResolution.SpoofAsSource(
                queryTargetPackage = context.sourcePackageName,
                visiblePackageName = context.sourcePackageName,
                spoofSignaturesAndSigningInfo = true,
                preserveIsolatedDataDirs = true,
            )
        } else {
            PackageQueryResolution.PassThrough
        }
    }

    fun resolveSystemServiceCallerPackage(
        serviceInterface: String,
        methodName: String,
        passedPackageName: String?,
        context: CloneIdentityContext,
    ): String? {
        if (passedPackageName.isNullOrEmpty()) return passedPackageName

        val isPackageManager = serviceInterface.endsWith("IPackageManager")
        if (isPackageManager && methodName in PACKAGE_MANAGER_SOURCE_QUERY_METHODS) {
            return if (passedPackageName == context.clonePackageName) {
                context.sourcePackageName
            } else {
                passedPackageName
            }
        }

        // For all other system services (Notification, Location, AppOps, Camera, ActivityManager,
        // ActivityTaskManager, PermissionManager, ContentService, etc.) and permission checks on PM:
        // align any spoofed sourcePackageName back to the real clonePackageName matching Linux UID.
        return if (passedPackageName == context.sourcePackageName) {
            context.clonePackageName
        } else {
            passedPackageName
        }
    }

    fun resolveAttributionChain(
        chain: List<AttributionSourceEntry>,
        context: CloneIdentityContext,
    ): List<AttributionSourceEntry> {
        return chain.map { entry ->
            val belongsToClone = entry.uid == context.cloneUid ||
                entry.packageName == context.sourcePackageName
            if (belongsToClone) {
                entry.copy(packageName = context.clonePackageName)
            } else {
                entry
            }
        }
    }

    fun resolveProviderAuthority(
        authority: String,
        ownedSourceAuthorities: Set<String>,
        context: CloneIdentityContext,
    ): String {
        if (authority !in ownedSourceAuthorities) {
            return authority
        }
        return when {
            authority == context.sourcePackageName -> "${context.clonePackageName}.provider"
            authority.startsWith("${context.sourcePackageName}.") ->
                "${context.clonePackageName}.${authority.removePrefix("${context.sourcePackageName}.")}"
            else -> "${context.clonePackageName}.$authority"
        }
    }
}
