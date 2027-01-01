package io.github.f10w.today.privileged;

interface ITodayShellService {
    void destroy() = 16777114; // Shizuku standard destroy transaction code
    String dumpBatteryStats(boolean checkinOnly) = 1;
    int getUid() = 2;
}
