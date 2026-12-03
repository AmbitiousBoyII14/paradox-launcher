/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 *
 * paradox_vbinderd — Clean-room userspace Android Binder IPC broker daemon.
 * Runs per-VM instance on <instanceDir>/run/sockets/vbinder.sock so rootless
 * guests have isolated ServiceManager registration, synchronous TRANSACT/REPLY
 * parcel routing, optional SCM_RIGHTS fd passing, and live service introspection
 * without requiring kernel /dev/binderfs privileges.
 */

#include "paradox_protocol.h"

#include <cerrno>
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <iostream>
#include <poll.h>
#include <sstream>
#include <string>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>
#include <unordered_map>
#include <vector>

namespace {

volatile sig_atomic_t g_stop = 0;

void handle_signal(int) {
    g_stop = 1;
}

bool read_exact(int fd, void* buf, size_t len) {
    uint8_t* p = static_cast<uint8_t*>(buf);
    size_t done = 0;
    while (done < len) {
        ssize_t n = recv(fd, p + done, len - done, 0);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        done += static_cast<size_t>(n);
    }
    return true;
}

bool write_exact(int fd, const void* buf, size_t len) {
    const uint8_t* p = static_cast<const uint8_t*>(buf);
    size_t done = 0;
    while (done < len) {
        ssize_t n = send(fd, p + done, len - done, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        done += static_cast<size_t>(n);
    }
    return true;
}

bool send_msg(
    int fd,
    uint32_t opcode,
    uint32_t txn_id,
    uint32_t handle,
    uint32_t code,
    int32_t status,
    uint32_t sender_pid,
    uint32_t sender_uid,
    const std::string& name,
    const std::vector<uint8_t>& payload
) {
    ParadoxVbinderHeader hdr{};
    hdr.magic = PARADOX_VBINDER_MAGIC;
    hdr.opcode = opcode;
    hdr.txn_id = txn_id;
    hdr.handle = handle;
    hdr.code = code;
    hdr.status = status;
    hdr.sender_pid = sender_pid;
    hdr.sender_uid = sender_uid;
    hdr.name_len = static_cast<uint32_t>(name.size());
    hdr.payload_len = static_cast<uint32_t>(payload.size());
    if (!write_exact(fd, &hdr, sizeof(hdr))) return false;
    if (!name.empty() && !write_exact(fd, name.data(), name.size())) return false;
    if (!payload.empty() && !write_exact(fd, payload.data(), payload.size())) return false;
    return true;
}

bool recv_msg(
    int fd,
    ParadoxVbinderHeader& hdr,
    std::string& name,
    std::vector<uint8_t>& payload
) {
    if (!read_exact(fd, &hdr, sizeof(hdr))) return false;
    if (hdr.magic != PARADOX_VBINDER_MAGIC) return false;
    if (hdr.name_len > PARADOX_VBINDER_MAX_NAME || hdr.payload_len > PARADOX_VBINDER_MAX_PAYLOAD) {
        return false;
    }
    name.assign(hdr.name_len, '\0');
    if (hdr.name_len > 0 && !read_exact(fd, name.data(), hdr.name_len)) return false;
    payload.resize(hdr.payload_len);
    if (hdr.payload_len > 0 && !read_exact(fd, payload.data(), hdr.payload_len)) return false;
    return true;
}

struct RegisteredService {
    uint32_t handle = 0;
    std::string name;
    int owner_fd = -1;
    uint32_t owner_pid = 0;
    uint32_t owner_uid = 0;
};

struct PendingTxn {
    int caller_fd = -1;
    uint32_t caller_txn_id = 0;
};

int run_broker(const std::string& sock_path) {
    signal(SIGTERM, handle_signal);
    signal(SIGINT, handle_signal);
    signal(SIGPIPE, SIG_IGN);

    unlink(sock_path.c_str());

    int listen_fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (listen_fd < 0) {
        std::cerr << "vbinderd: socket() failed: " << strerror(errno) << "\n" << std::flush;
        return 1;
    }

    struct sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    if (sock_path.size() >= sizeof(addr.sun_path)) {
        std::cerr << "vbinderd: socket path too long (" << sock_path.size() << " >= 108)\n" << std::flush;
        close(listen_fd);
        return 2;
    }
    memcpy(addr.sun_path, sock_path.c_str(), sock_path.size() + 1);

    if (bind(listen_fd, reinterpret_cast<struct sockaddr*>(&addr), sizeof(addr)) != 0) {
        std::cerr << "vbinderd: bind(" << sock_path << ") failed: " << strerror(errno) << "\n" << std::flush;
        close(listen_fd);
        return 3;
    }
    chmod(sock_path.c_str(), 0666);

    if (listen(listen_fd, 64) != 0) {
        std::cerr << "vbinderd: listen() failed: " << strerror(errno) << "\n" << std::flush;
        close(listen_fd);
        unlink(sock_path.c_str());
        return 4;
    }

    const time_t start_time = time(nullptr);
    uint32_t next_handle = 1;
    uint32_t next_broker_txn = 1;
    uint64_t total_txns = 0;

    std::vector<int> clients;
    std::unordered_map<uint32_t, RegisteredService> services_by_handle;
    std::unordered_map<std::string, uint32_t> handle_by_name;
    std::unordered_map<uint32_t, PendingTxn> pending_txns;

    auto cleanup_client = [&](int cfd) {
        std::vector<uint32_t> drop_handles;
        for (const auto& kv : services_by_handle) {
            if (kv.second.owner_fd == cfd) drop_handles.push_back(kv.first);
        }
        for (uint32_t h : drop_handles) {
            handle_by_name.erase(services_by_handle[h].name);
            services_by_handle.erase(h);
        }
        std::vector<uint32_t> drop_txns;
        for (const auto& kv : pending_txns) {
            if (kv.second.caller_fd == cfd) drop_txns.push_back(kv.first);
        }
        for (uint32_t tid : drop_txns) pending_txns.erase(tid);
        close(cfd);
    };

    while (!g_stop) {
        std::vector<struct pollfd> pfds;
        pfds.reserve(1 + clients.size());
        pfds.push_back({listen_fd, POLLIN, 0});
        for (int cfd : clients) {
            pfds.push_back({cfd, POLLIN, 0});
        }

        int ready = poll(pfds.data(), static_cast<nfds_t>(pfds.size()), 500);
        if (ready < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (ready == 0) continue;

        int newly_accepted = -1;
        if (pfds[0].revents & POLLIN) {
            newly_accepted = accept(listen_fd, nullptr, nullptr);
        }

        std::vector<int> alive_clients;
        alive_clients.reserve(clients.size() + (newly_accepted >= 0 ? 1 : 0));
        for (size_t i = 0; i < clients.size(); ++i) {
            int cfd = clients[i];
            short rev = pfds[i + 1].revents;
            if (rev & (POLLERR | POLLHUP | POLLNVAL)) {
                cleanup_client(cfd);
                continue;
            }
            if (!(rev & POLLIN)) {
                alive_clients.push_back(cfd);
                continue;
            }

            ParadoxVbinderHeader hdr{};
            std::string name;
            std::vector<uint8_t> payload;
            if (!recv_msg(cfd, hdr, name, payload)) {
                cleanup_client(cfd);
                continue;
            }

            switch (hdr.opcode) {
                case VBINDER_OP_PING: {
                    const char* pong = "PONG";
                    std::vector<uint8_t> p(pong, pong + 4);
                    send_msg(cfd, VBINDER_OP_REPLY, hdr.txn_id, 0, hdr.code, 0,
                             static_cast<uint32_t>(getpid()), 0, "", p);
                    break;
                }
                case VBINDER_OP_SET_CONTEXT_MGR: {
                    const std::string mgr_name = name.empty() ? "android.os.IServiceManager" : name;
                    services_by_handle[0] = RegisteredService{0, mgr_name, cfd, hdr.sender_pid, hdr.sender_uid};
                    handle_by_name[mgr_name] = 0;
                    send_msg(cfd, VBINDER_OP_REPLY, hdr.txn_id, 0, 0, 0,
                             static_cast<uint32_t>(getpid()), 0, mgr_name, {});
                    break;
                }
                case VBINDER_OP_ADD_SERVICE: {
                    if (name.empty()) {
                        send_msg(cfd, VBINDER_OP_ERROR, hdr.txn_id, 0, 0, -EINVAL, 0, 0, "", {});
                        break;
                    }
                    auto it = handle_by_name.find(name);
                    uint32_t h = (it != handle_by_name.end() && it->second != 0) ? it->second : next_handle++;
                    services_by_handle[h] = RegisteredService{h, name, cfd, hdr.sender_pid, hdr.sender_uid};
                    handle_by_name[name] = h;
                    send_msg(cfd, VBINDER_OP_REPLY, hdr.txn_id, h, 0, 0,
                             static_cast<uint32_t>(getpid()), 0, name, {});
                    break;
                }
                case VBINDER_OP_GET_SERVICE: {
                    auto it = handle_by_name.find(name);
                    if (it == handle_by_name.end()) {
                        send_msg(cfd, VBINDER_OP_REPLY, hdr.txn_id, 0, 0, -ENOENT, 0, 0, name, {});
                    } else {
                        const auto& svc = services_by_handle[it->second];
                        send_msg(cfd, VBINDER_OP_REPLY, hdr.txn_id, svc.handle, 0, 0,
                                 svc.owner_pid, svc.owner_uid, svc.name, {});
                    }
                    break;
                }
                case VBINDER_OP_LIST_SERVICES: {
                    std::ostringstream oss;
                    for (const auto& kv : services_by_handle) {
                        const auto& s = kv.second;
                        oss << s.handle << ":" << s.name << ":pid=" << s.owner_pid << ":uid=" << s.owner_uid << "\n";
                    }
                    std::string list_str = oss.str();
                    std::vector<uint8_t> p(list_str.begin(), list_str.end());
                    send_msg(cfd, VBINDER_OP_REPLY, hdr.txn_id,
                             static_cast<uint32_t>(services_by_handle.size()), 0, 0,
                             static_cast<uint32_t>(getpid()), 0, "", p);
                    break;
                }
                case VBINDER_OP_STATS: {
                    uint32_t cm_pid = 0;
                    auto cmit = services_by_handle.find(0);
                    if (cmit != services_by_handle.end()) cm_pid = cmit->second.owner_pid;
                    std::ostringstream oss;
                    oss << "vbinder_ok=1\n"
                        << "broker_pid=" << getpid() << "\n"
                        << "context_mgr_pid=" << cm_pid << "\n"
                        << "services=" << services_by_handle.size() << "\n"
                        << "clients=" << clients.size() << "\n"
                        << "transactions=" << total_txns << "\n"
                        << "uptime_sec=" << (time(nullptr) - start_time) << "\n";
                    std::string st = oss.str();
                    std::vector<uint8_t> p(st.begin(), st.end());
                    send_msg(cfd, VBINDER_OP_REPLY, hdr.txn_id, 0, 0, 0,
                             static_cast<uint32_t>(getpid()), 0, "", p);
                    break;
                }
                case VBINDER_OP_TRANSACT: {
                    auto it = services_by_handle.find(hdr.handle);
                    if (it == services_by_handle.end()) {
                        if ((hdr.status & PARADOX_TF_ONE_WAY) == 0) {
                            send_msg(cfd, VBINDER_OP_REPLY, hdr.txn_id, hdr.handle, hdr.code, -ENOENT, 0, 0, "", {});
                        }
                        break;
                    }
                    uint32_t btxn = next_broker_txn++;
                    ++total_txns;
                    bool one_way = (hdr.status & PARADOX_TF_ONE_WAY) != 0;
                    if (!one_way) {
                        pending_txns[btxn] = PendingTxn{cfd, hdr.txn_id};
                    }
                    if (!send_msg(it->second.owner_fd, VBINDER_OP_TRANSACT, btxn, hdr.handle,
                                  hdr.code, hdr.status, hdr.sender_pid, hdr.sender_uid, name, payload)) {
                        if (!one_way) {
                            pending_txns.erase(btxn);
                            send_msg(cfd, VBINDER_OP_REPLY, hdr.txn_id, hdr.handle, hdr.code, -EPIPE, 0, 0, "", {});
                        }
                    }
                    break;
                }
                case VBINDER_OP_REPLY: {
                    auto it = pending_txns.find(hdr.txn_id);
                    if (it != pending_txns.end()) {
                        PendingTxn pt = it->second;
                        pending_txns.erase(it);
                        send_msg(pt.caller_fd, VBINDER_OP_REPLY, pt.caller_txn_id, hdr.handle,
                                 hdr.code, hdr.status, hdr.sender_pid, hdr.sender_uid, name, payload);
                    }
                    break;
                }
                default:
                    send_msg(cfd, VBINDER_OP_ERROR, hdr.txn_id, 0, 0, -ENOSYS, 0, 0, "", {});
                    break;
            }
            alive_clients.push_back(cfd);
        }
        if (newly_accepted >= 0) {
            alive_clients.push_back(newly_accepted);
        }
        clients = std::move(alive_clients);
    }

    for (int cfd : clients) close(cfd);
    close(listen_fd);
    unlink(sock_path.c_str());
    return 0;
}

int connect_broker(const std::string& sock_path) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    if (sock_path.size() >= sizeof(addr.sun_path)) {
        close(fd);
        return -1;
    }
    memcpy(addr.sun_path, sock_path.c_str(), sock_path.size() + 1);
    if (connect(fd, reinterpret_cast<struct sockaddr*>(&addr), sizeof(addr)) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

int cmd_query(const std::string& sock_path, uint32_t op) {
    int fd = connect_broker(sock_path);
    if (fd < 0) {
        std::cerr << "vbinderd: cannot connect to " << sock_path << ": " << strerror(errno) << "\n" << std::flush;
        return 1;
    }
    if (!send_msg(fd, op, 1, 0, 0, 0, static_cast<uint32_t>(getpid()), 0, "", {})) {
        close(fd);
        return 2;
    }
    ParadoxVbinderHeader hdr{};
    std::string name;
    std::vector<uint8_t> payload;
    if (!recv_msg(fd, hdr, name, payload)) {
        close(fd);
        return 3;
    }
    close(fd);
    std::cout << std::string(payload.begin(), payload.end()) << std::flush;
    return hdr.status == 0 ? 0 : 4;
}

int cmd_selftest(const std::string& sock_path) {
    // Two independent connections simulate Service Provider process + Client process
    int svc_fd = connect_broker(sock_path);
    int cli_fd = connect_broker(sock_path);
    if (svc_fd < 0 || cli_fd < 0) {
        std::cerr << "vbinderd selftest: failed to connect to " << sock_path << "\n" << std::flush;
        if (svc_fd >= 0) close(svc_fd);
        if (cli_fd >= 0) close(cli_fd);
        return 1;
    }

    const std::string svc_name = "com.paradox.selftest.echo";
    if (!send_msg(svc_fd, VBINDER_OP_ADD_SERVICE, 10, 0, 0, 0, static_cast<uint32_t>(getpid()), 0, svc_name, {})) {
        close(svc_fd);
        close(cli_fd);
        return 2;
    }
    ParadoxVbinderHeader rh{};
    std::string rn;
    std::vector<uint8_t> rp;
    if (!recv_msg(svc_fd, rh, rn, rp) || rh.status != 0 || rh.handle == 0) {
        close(svc_fd);
        close(cli_fd);
        return 3;
    }
    uint32_t handle = rh.handle;

    if (!send_msg(cli_fd, VBINDER_OP_GET_SERVICE, 11, 0, 0, 0, static_cast<uint32_t>(getpid()), 0, svc_name, {}) ||
        !recv_msg(cli_fd, rh, rn, rp) || rh.status != 0 || rh.handle != handle) {
        close(svc_fd);
        close(cli_fd);
        return 4;
    }

    const std::string msg = "PARADOX_VBINDER_PARCEL_OK";
    std::vector<uint8_t> req_payload(msg.begin(), msg.end());
    if (!send_msg(cli_fd, VBINDER_OP_TRANSACT, 12, handle, 0x101, 0, static_cast<uint32_t>(getpid()), 0, "", req_payload)) {
        close(svc_fd);
        close(cli_fd);
        return 5;
    }

    // Service receives TRANSACT and replies
    ParadoxVbinderHeader th{};
    std::string tn;
    std::vector<uint8_t> tp;
    if (!recv_msg(svc_fd, th, tn, tp) || th.opcode != VBINDER_OP_TRANSACT || th.code != 0x101) {
        close(svc_fd);
        close(cli_fd);
        return 6;
    }
    std::string reply_str = "ECHO:" + std::string(tp.begin(), tp.end());
    std::vector<uint8_t> reply_payload(reply_str.begin(), reply_str.end());
    if (!send_msg(svc_fd, VBINDER_OP_REPLY, th.txn_id, handle, th.code, 0, static_cast<uint32_t>(getpid()), 0, "", reply_payload)) {
        close(svc_fd);
        close(cli_fd);
        return 7;
    }

    // Client receives REPLY
    if (!recv_msg(cli_fd, rh, rn, rp) || rh.opcode != VBINDER_OP_REPLY || rh.status != 0) {
        close(svc_fd);
        close(cli_fd);
        return 8;
    }
    std::string got(rp.begin(), rp.end());
    close(cli_fd);
    close(svc_fd);

    bool ok = (got == "ECHO:PARADOX_VBINDER_PARCEL_OK");
    std::cout << "selftest_ok=" << (ok ? 1 : 0) << "\n"
              << "handle=" << handle << "\n"
              << "reply=" << got << "\n"
              << std::flush;
    return ok ? 0 : 9;
}

} // namespace

int main(int argc, char** argv) {
    if (argc < 3) {
        std::cerr << "Usage: paradox_vbinderd <--serve|--stats|--list|--selftest> <socket_path>\n";
        return 1;
    }
    std::string mode = argv[1];
    std::string sock = argv[2];
    if (mode == "--serve") return run_broker(sock);
    if (mode == "--stats") return cmd_query(sock, VBINDER_OP_STATS);
    if (mode == "--list") return cmd_query(sock, VBINDER_OP_LIST_SERVICES);
    if (mode == "--selftest") return cmd_selftest(sock);
    std::cerr << "Unknown mode: " << mode << "\n";
    return 1;
}
