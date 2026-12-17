package io.github.panictitan.miracast.shizuku;

import io.github.panictitan.miracast.shizuku.IWfdShellCallback;

interface IWfdShellService {
    void destroy() = 16777114;
    void registerCallback(IWfdShellCallback callback) = 1;
    void unregisterCallback(IWfdShellCallback callback) = 2;
    String enableWfdSink(String deviceName, int ctrlPort, int maxThroughputMbps, boolean createGroup) = 3;
    String disableWfdSink() = 4;
    String discoverPeers() = 5;
    String getStatusJson() = 6;
    String resolvePeerIp(String interfaceHint) = 7;
    String pokeP2p(boolean discoveryStopped, boolean connectionFailed) = 8;
    String enableWfdSinkWithBand(String deviceName, int ctrlPort, int maxThroughputMbps, boolean createGroup, String p2pBand) = 9;
    String setLowLatencySessionBoost(boolean active, String appPackage, int appUid) = 10;
    String setPreservePersistentP2pGroup(boolean preserve) = 11;
}

