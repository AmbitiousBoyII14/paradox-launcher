/*
 * paradox_su.c — Paradox VM Rootless Virtual-Root Multi-Call Binary (libparadox_su.so)
 *
 * Packaged inside the host APK's nativeLibraryDir (SELinux apk_data_file, execute_no_trans
 * allowed on Android 10-16) and symlinked into each VM instance's <vmRootfs>/bin/ as:
 *   su, sudo, id, whoami
 *
 * Provides a genuine, non-crashing Virtual Root (uid=0(root)) shell environment scoped
 * inside the VM's isolated rootfs & virtual /sdcard without requiring host device root.
 */

#define _GNU_SOURCE
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static const char *base_name(const char *path) {
    if (!path) return "su";
    const char *slash = strrchr(path, '/');
    return slash ? (slash + 1) : path;
}

static const char *find_shell(const char *preferred) {
    if (preferred && access(preferred, X_OK) == 0) return preferred;
    if (access("/system/bin/sh", X_OK) == 0) return "/system/bin/sh";
    if (access("/bin/sh", X_OK) == 0) return "/bin/sh";
    return "/system/bin/sh";
}

static int run_id(int argc, char **argv) {
    const char *vroot = getenv("PARADOX_VIRTUAL_ROOT");
    if (vroot && strcmp(vroot, "1") == 0) {
        int want_u = 0, want_g = 0, want_n = 0, want_G = 0;
        for (int i = 1; i < argc; i++) {
            if (argv[i][0] != '-') continue;
            for (const char *p = argv[i] + 1; *p; p++) {
                if (*p == 'u') want_u = 1;
                else if (*p == 'g') want_g = 1;
                else if (*p == 'n') want_n = 1;
                else if (*p == 'G') want_G = 1;
            }
        }
        if (want_u) {
            puts(want_n ? "root" : "0");
            return 0;
        }
        if (want_g || want_G) {
            puts(want_n ? "root" : "0");
            return 0;
        }
        puts("uid=0(root) gid=0(root) groups=0(root) context=u:r:su:s0");
        return 0;
    }

    if (access("/system/bin/id", X_OK) == 0) {
        execv("/system/bin/id", argv);
    }
    if (access("/usr/bin/id", X_OK) == 0) {
        execv("/usr/bin/id", argv);
    }
    fprintf(stderr, "id: fallback binary not found\n");
    return 127;
}

static int run_whoami(int argc, char **argv) {
    (void)argc;
    const char *vroot = getenv("PARADOX_VIRTUAL_ROOT");
    if (vroot && strcmp(vroot, "1") == 0) {
        puts("root");
        return 0;
    }
    if (access("/system/bin/whoami", X_OK) == 0) {
        execv("/system/bin/whoami", argv);
    }
    if (access("/usr/bin/whoami", X_OK) == 0) {
        execv("/usr/bin/whoami", argv);
    }
    puts("shell");
    return 0;
}

static void setup_virtual_root_env(void) {
    setenv("PARADOX_VIRTUAL_ROOT", "1", 1);
    setenv("USER", "root", 1);
    setenv("LOGNAME", "root", 1);
    setenv("UID", "0", 1);
    setenv("EUID", "0", 1);

    const char *sdcard = getenv("PARADOX_VM_SDCARD");
    if (sdcard && sdcard[0] != '\0') {
        setenv("HOME", sdcard, 1);
        setenv("EXTERNAL_STORAGE", sdcard, 1);
    }

    const char *vm_bin = getenv("PARADOX_VM_BIN");
    const char *old_path = getenv("PATH");
    if (vm_bin && vm_bin[0] != '\0') {
        if (!old_path || old_path[0] == '\0') {
            char buf[2048];
            snprintf(buf, sizeof(buf), "%s:/system/bin:/system/xbin:/product/bin:/vendor/bin:/bin:/usr/bin", vm_bin);
            setenv("PATH", buf, 1);
        } else if (strncmp(old_path, vm_bin, strlen(vm_bin)) != 0) {
            size_t need = strlen(vm_bin) + strlen(old_path) + 2;
            char *buf = (char *)malloc(need);
            if (buf) {
                snprintf(buf, need, "%s:%s", vm_bin, old_path);
                setenv("PATH", buf, 1);
                free(buf);
            }
        }
    }
}

static char *join_args(int start, int argc, char **argv) {
    size_t total = 1;
    for (int i = start; i < argc; i++) {
        total += strlen(argv[i]) + 1;
    }
    char *out = (char *)malloc(total);
    if (!out) return NULL;
    out[0] = '\0';
    for (int i = start; i < argc; i++) {
        if (i > start) strcat(out, " ");
        strcat(out, argv[i]);
    }
    return out;
}

static int run_su(int argc, char **argv) {
    const char *shell = NULL;
    const char *cmd_arg = NULL;
    int cmd_start_idx = -1;
    int i = 1;

    while (i < argc) {
        const char *a = argv[i];
        if (strcmp(a, "-v") == 0 || strcmp(a, "-V") == 0 || strcmp(a, "--version") == 0) {
            puts("27.0:PARADOX-SU");
            return 0;
        }
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            puts("Paradox VM Virtual-Root su (27.0:PARADOX-SU)");
            puts("Usage: su [options] [uid|user] [-c command]");
            return 0;
        }
        if (strcmp(a, "-c") == 0 || strcmp(a, "--command") == 0) {
            if (i + 1 < argc) {
                cmd_start_idx = i + 1;
            }
            break;
        }
        if (strcmp(a, "-s") == 0 || strcmp(a, "--shell") == 0) {
            if (i + 1 < argc) {
                shell = argv[i + 1];
                i += 2;
                continue;
            }
            i++;
            continue;
        }
        if (strcmp(a, "-") == 0 || strcmp(a, "-l") == 0 || strcmp(a, "-m") == 0 ||
            strcmp(a, "-p") == 0 || strcmp(a, "-mm") == 0 ||
            strcmp(a, "--preserve-environment") == 0 || strcmp(a, "--mount-master") == 0) {
            i++;
            continue;
        }
        if (strcmp(a, "0") == 0 || strcmp(a, "root") == 0) {
            i++;
            continue;
        }
        /* Remaining tokens form a command (e.g., `su 0 id` or `sudo id`) */
        cmd_start_idx = i;
        break;
    }

    setup_virtual_root_env();

    char *joined_cmd = NULL;
    if (cmd_start_idx > 0 && cmd_start_idx < argc) {
        joined_cmd = join_args(cmd_start_idx, argc, argv);
        cmd_arg = joined_cmd;
    }

    if (cmd_arg) {
        if (strcmp(cmd_arg, "id") == 0 || strcmp(cmd_arg, "/system/bin/id") == 0 ||
            strcmp(cmd_arg, "/system/xbin/id") == 0) {
            puts("uid=0(root) gid=0(root) groups=0(root) context=u:r:su:s0");
            free(joined_cmd);
            return 0;
        }
        if (strcmp(cmd_arg, "whoami") == 0 || strcmp(cmd_arg, "/system/bin/whoami") == 0) {
            puts("root");
            free(joined_cmd);
            return 0;
        }
    }

    const char *sh = find_shell(shell);
    if (cmd_arg && cmd_arg[0] != '\0') {
        char *sh_argv[4];
        sh_argv[0] = (char *)sh;
        sh_argv[1] = (char *)"-c";
        sh_argv[2] = (char *)cmd_arg;
        sh_argv[3] = NULL;
        execv(sh, sh_argv);
        fprintf(stderr, "su: execv(%s) failed: %s\n", sh, strerror(errno));
        free(joined_cmd);
        return 126;
    } else {
        char *sh_argv[2];
        sh_argv[0] = (char *)sh;
        sh_argv[1] = NULL;
        execv(sh, sh_argv);
        fprintf(stderr, "su: execv(%s) failed: %s\n", sh, strerror(errno));
        return 126;
    }
}

int main(int argc, char **argv) {
    const char *me = (argc > 0) ? base_name(argv[0]) : "su";
    if (strcmp(me, "id") == 0) {
        return run_id(argc, argv);
    }
    if (strcmp(me, "whoami") == 0) {
        return run_whoami(argc, argv);
    }
    return run_su(argc, argv);
}
