package com.infinitecloner.manager.shizuku;

import android.os.ParcelFileDescriptor;

interface IShizukuInstallService {
    String installApkFromFd(in ParcelFileDescriptor apkFd, long apkSize, String expectedPackageName);
    void destroy();
}
