package com.infinitecloner.stub

import android.app.AppComponentFactory
import android.app.Application
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ProviderInfo
import com.infinitecloner.core.runtime.BootstrapDecision
import com.infinitecloner.core.runtime.CloneIdentityContext
import com.infinitecloner.core.runtime.CloneStoragePolicyContext
import com.infinitecloner.core.runtime.VirtualDeviceProfile

internal object StubRuntimeSession {
    @Volatile
    var decision: BootstrapDecision? = null

    @Volatile
    var clonePackageName: String = ""

    @Volatile
    var targetPackageName: String? = null

    @Volatile
    var stubClassLoader: ClassLoader? = null

    @Volatile
    var cloneClassLoader: ClassLoader? = null

    @Volatile
    var loadedApk: Any? = null

    @Volatile
    var stubApplicationInfo: ApplicationInfo? = null

    @Volatile
    var sourceApplication: Application? = null

    @Volatile
    var sourceAppComponentFactory: AppComponentFactory? = null

    @Volatile
    var sourceActivities: Map<String, ActivityInfo> = emptyMap()

    @Volatile
    var sourceOwnedAuthorities: Set<String> = emptySet()

    @Volatile
    var sourceProviders: List<ProviderInfo> = emptyList()

    @Volatile
    var sourceApplicationTheme: Int = 0

    @Volatile
    var storagePolicyContext: CloneStoragePolicyContext? = null

    @Volatile
    var identityContext: CloneIdentityContext? = null

    @Volatile
    var virtualDeviceProfile: VirtualDeviceProfile? = null

    fun activeClassLoader(): ClassLoader? {
        val fromLoadedApk = loadedApk?.let {
            AndroidReflection.getFieldValue(it, "mClassLoader") as? ClassLoader
        }
        return fromLoadedApk ?: cloneClassLoader
    }
}
