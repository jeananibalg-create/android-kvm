package com.kvm.mouse;

interface IPrivileged {
    int startRemote(String host, int port) = 1;
    oneway void stopRemote() = 2;
    oneway void wakeScreen() = 3;

    boolean mouseCreate() = 4;
    oneway void mouseReport(int buttons, int dx, int dy, int wheel, int pan) = 5;
    oneway void mousePlace(int slamX, int slamY, int moveX, int moveY) = 6;
    void mouseDestroy() = 7;
    String diagnose() = 8;
    int getPointerSpeed() = 9;
    oneway void setPointerSpeed(int speed) = 10;

    void destroy() = 16777114;
}
