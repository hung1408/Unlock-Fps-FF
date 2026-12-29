package com.unlockfps.ff;

import android.os.ParcelFileDescriptor;

interface IShellService {
    void destroy();
    String exec(String command, int timeoutSec);
    String copyFileFd(in ParcelFileDescriptor srcFd, String dstPath, long lastModifiedMs);
    ParcelFileDescriptor captureScreenFd();
    int createVirtualDisplay(int width, int height, int dpi);
    String getLastVdError();
    ParcelFileDescriptor captureVirtualDisplayFd();
    void destroyVirtualDisplay();
    String scanBackupDir(String backupDir);
    int deletePath(String path);
}
