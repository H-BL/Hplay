package com.sgmw.lingos.hvac;

// 星光 F510CV2 原厂空调 359。显式编号是相对 FIRST_CALL_TRANSACTION 的偏移。
interface IHvac {
    int getScene() = 0;
    boolean isSceneOn() = 1;
    void setScene(int mode, boolean on) = 4;
    int getWindLevel() = 6;
    void setWindLevel(int level) = 7;
    int getWindMode() = 8;
    void setWindMode(int mode) = 9;
    int getTempLevel() = 10;
    void setTemLevel(int raw) = 11;
    boolean getOnOffStatus() = 12;
    void setOnOffStatus(boolean on) = 13;
    boolean isBeforeDeforestOn() = 15;
    void setBeforeDeforestOn(boolean on) = 16;
    void setLoopMode(int mode) = 17;
    int getLoopMode() = 18;
    boolean getAcStatus() = 22;
}
