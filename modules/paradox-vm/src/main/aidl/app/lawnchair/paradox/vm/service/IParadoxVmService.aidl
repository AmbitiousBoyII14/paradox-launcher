package app.lawnchair.paradox.vm.service;

/**
 * Controlled IPC contract between Paradox Launcher and the Paradox VM module service.
 */
interface IParadoxVmService {
    String getEngineVersion();
    String probeHostCapabilitiesJson();
    String listInstancesJson();
    boolean startInstance(String instanceId);
    boolean stopInstance(String instanceId, boolean forceKill);
    boolean resetInstance(String instanceId);
    String execInGuest(String instanceId, String command);
    boolean installApkInGuest(String instanceId, String hostApkPath);
    String getInstanceDiagnostics(String instanceId);
}
