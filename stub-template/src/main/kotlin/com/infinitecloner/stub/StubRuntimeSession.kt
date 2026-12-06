package com.infinitecloner.stub

import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import com.infinitecloner.core.runtime.BootstrapDecision

internal object StubRuntimeSession {
    @Volatile
    var decision: BootstrapDecision? = null

    @Volatile
    var clonePackageName: String = ""

    @Volatile
    var targetPackageName: String? = null

    @Volatile
    var cloneClassLoader: ClassLoader? = null

    @Volatile
    var stubApplicationInfo: ApplicationInfo? = null

    @Volatile
    var sourceActivities: Map<String, ActivityInfo> = emptyMap()

    @Volatile
    var sourceApplicationTheme: Int = 0
}
