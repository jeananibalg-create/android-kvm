package com.kvm.mouse;

interface IPrivileged {
    int startRemote(String host, int port) = 1;
    oneway void stopRemote() = 2;
    oneway void wakeScreen() = 3;
    oneway void sleepScreen() = 4;

    boolean mouseCreate() = 5;
    oneway void mouseReport(int buttons, int dx, int dy, int wheel, int pan) = 6;
    oneway void mousePlace(int slamX, int slamY, int moveX, int moveY) = 7;
    void mouseDestroy() = 8;
    String diagnose() = 9;
    oneway void mouseAbs(int absX, int absY) = 10;
    int getPointerSpeed() = 11;
    oneway void setPointerSpeed(int speed) = 12;

    void destroy() = 16777114;
}
