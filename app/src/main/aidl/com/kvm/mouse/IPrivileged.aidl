package com.kvm.mouse;

interface IPrivileged {
    int startRemote(String host, int port) = 1;
    oneway void stopRemote() = 2;
    oneway void wakeScreen() = 3;

    oneway void mouseMove(float x, float y, int buttons, int wheel, int pan, int displayId) = 4;
    oneway void mouseExit(float x, float y, int displayId) = 5;
    String diagnose() = 6;
    int getPointerSpeed() = 7;
    String syncCursor(float x, float y, boolean visible, int displayId, float density) = 8;

    void destroy() = 16777114;
}
