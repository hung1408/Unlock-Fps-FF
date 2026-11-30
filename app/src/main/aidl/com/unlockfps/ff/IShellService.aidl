package com.unlockfps.ff;

import android.os.ParcelFileDescriptor;

interface IShellService {
    void destroy();
    String exec(String command, int timeoutSec);
    String copyFileFd(in ParcelFileDescriptor srcFd, String dstPath, long lastModifiedMs);
    ParcelFileDescriptor captureScreenFd();
    String scanBackupDir(String backupDir);
    int deletePath(String path);
}
