# Paradox VM engine — grafted into Paradox Launcher

This directory holds the VM engine from `paradox-vm-2` (v2.14), copied verbatim:

```
vm/com/paradox/vm/vspace/   23 files — virtual space runtime, hooks, stub activities, root/VM storage
vm/com/paradox/vm/engine/    8 files — ARM64 ptrace engine, ROM manager, framebuffer bridge
vm-cpp/                     native sources (paradox_su.c, paradox_loader.cpp, vbinderd, system_server)
```

Deliberately NOT copied: `com/paradox/vm/ui/*` (the VM app's Compose UI). The launcher's own UI is
the UI. Only `VirtualSpaceCrashActivity` is kept, because it is launched from the engine, not from
a screen.

Additions made for the graft (all new files, nothing in the launcher's existing code is rewritten):

- `LauncherVmHost.kt` — the seam. Called once from `LawnchairApp.onCreate`; boots
  `VirtualSpaceRuntime` in the launcher process so the hooks compile and work, and exposes
  `launchGuest()` for the UI to call.
- `LauncherRootFlow.kt` — the root workflow: native binaries out of the APK, the VM rootfs, and the
  `paradox_su` shim (simulated, no device root required).
- `VmGuestLauncherSheet` — wired later (UI hook-up comes after the engine boots).
