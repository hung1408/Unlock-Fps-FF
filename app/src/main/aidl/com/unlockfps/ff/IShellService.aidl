package com.unlockfps.ff;

interface IShellService {
    void destroy();
    String exec(String command, int timeoutSec);
    int copyFile(String srcPath, String dstPath, long lastModifiedMs);
    int deletePath(String path);
}
