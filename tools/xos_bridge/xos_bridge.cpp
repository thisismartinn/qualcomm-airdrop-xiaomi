// Native Android Binder HAL implementing com.domestic.xoscomm.IDomesticXOsComm/default
// for HyperOS 4 stock Xiaomi Share ("Share with Apple devices") on Xiaomi 17 Ultra (nezha).
//
// Delegates radio + xos0 TAP lifecycle to `airdropctl xos-start <ch>` / `airdropctl xos-stop`,
// reusing our verified S26U Wonder Gen-2 + 0x7f7f TSF channel-hopping + RSSI peer-AST stack
// without needing a separate wonder.ko kernel module.

#include <android/binder_ibinder.h>
#include <android/binder_parcel.h>
#include <android/binder_status.h>

#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dlfcn.h>
#include <ifaddrs.h>
#include <memory>
#include <mutex>
#include <net/if.h>
#include <netinet/in.h>
#include <string>
#include <sys/socket.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>

namespace {

constexpr const char *DESCRIPTOR = "com.domestic.xoscomm.IDomesticXOsComm";
constexpr const char *INSTANCE = "com.domestic.xoscomm.IDomesticXOsComm/default";
constexpr const char *DEFAULT_CTL = "/data/adb/modules/razr-airdrop/bin/airdropctl";
constexpr const char *XOS_IFACE = "xos0";

struct Result {
    int err = 0;
    std::string msg;
    explicit operator bool() const { return err == 0; }
};

bool iface_has_link_local(const char *ifname)
{
    unsigned idx = if_nametoindex(ifname);
    if (idx == 0)
        return false;

    struct ifaddrs *ifap = nullptr;
    if (getifaddrs(&ifap) != 0 || !ifap)
        return false;

    bool ready = false;
    for (struct ifaddrs *ifa = ifap; ifa; ifa = ifa->ifa_next) {
        if (!ifa->ifa_name || !ifa->ifa_addr)
            continue;
        if (std::strcmp(ifa->ifa_name, ifname) != 0)
            continue;
        if ((ifa->ifa_flags & IFF_UP) == 0)
            continue;
        if (ifa->ifa_addr->sa_family == AF_INET6) {
            auto *sin6 = reinterpret_cast<struct sockaddr_in6 *>(ifa->ifa_addr);
            if (IN6_IS_ADDR_LINKLOCAL(&sin6->sin6_addr)) {
                ready = true;
                break;
            }
        }
    }
    freeifaddrs(ifap);
    return ready;
}

int run_ctl(const std::string &ctl_path, const char *arg1, const char *arg2 = nullptr)
{
    pid_t pid = fork();
    if (pid < 0)
        return -errno;
    if (pid == 0) {
        if (arg2) {
            execl(ctl_path.c_str(), ctl_path.c_str(), arg1, arg2, static_cast<char *>(nullptr));
        } else {
            execl(ctl_path.c_str(), ctl_path.c_str(), arg1, static_cast<char *>(nullptr));
        }
        _exit(127);
    }
    int status = 0;
    while (waitpid(pid, &status, 0) < 0) {
        if (errno != EINTR)
            return -errno;
    }
    if (WIFEXITED(status))
        return WEXITSTATUS(status);
    return 128 + WTERMSIG(status);
}

class XosSession {
public:
    explicit XosSession(std::string ctl_path) : ctl_path_(std::move(ctl_path)) {}

    Result start(uint64_t owner, int channel)
    {
        if (!owner)
            return {EINVAL, "client token is required"};
        if (channel != 6 && channel != 149)
            return {EOPNOTSUPP, "only channels 6 and 149 are supported"};

        if (running_) {
            if (owner_ != owner || channel_ != channel)
                return {EBUSY, "another session is active"};
            if (iface_has_link_local(XOS_IFACE))
                return {0, "already running"};
            stop_internal();
        }

        char ch_buf[16];
        std::snprintf(ch_buf, sizeof(ch_buf), "%d", channel);
        std::fprintf(stderr, "[xos_bridge] start(owner=%llu, channel=%d)\n",
                     static_cast<unsigned long long>(owner), channel);
        int rc = run_ctl(ctl_path_, "xos-start", ch_buf);
        if (rc != 0) {
            std::fprintf(stderr, "[xos_bridge] airdropctl xos-start %d failed rc=%d\n", channel, rc);
            run_ctl(ctl_path_, "xos-stop");
            return {EIO, "airdropctl xos-start failed rc=" + std::to_string(rc)};
        }

        // Wait briefly for xos0 UP + non-tentative fe80:: link-local (airdropctl already waits).
        bool ready = false;
        for (int i = 0; i < 25; ++i) {
            if (iface_has_link_local(XOS_IFACE)) {
                ready = true;
                break;
            }
            usleep(100000);
        }
        if (!ready) {
            std::fprintf(stderr, "[xos_bridge] xos0 did not become UP with IPv6 link-local\n");
            run_ctl(ctl_path_, "xos-stop");
            return {ETIMEDOUT, "xos0 link-local timeout"};
        }

        running_ = true;
        owner_ = owner;
        channel_ = channel;
        return {0, "running"};
    }

    Result stop()
    {
        return stop_internal();
    }

    Result client_died(uint64_t owner)
    {
        if (!running_ || owner_ != owner)
            return {0, "stale death ignored"};
        std::fprintf(stderr, "[xos_bridge] client died (owner=%llu); stopping xos0\n",
                     static_cast<unsigned long long>(owner));
        return stop_internal();
    }

    std::string status() const
    {
        if (!running_)
            return "STOPPED";
        bool up = iface_has_link_local(XOS_IFACE);
        return "RUNNING channel=" + std::to_string(channel_) +
               " iface=xos0 evloop=" + (up ? "up" : "down");
    }

    bool owns_resources() const { return running_; }

private:
    Result stop_internal()
    {
        if (!running_)
            return {0, "already stopped"};
        std::fprintf(stderr, "[xos_bridge] stop(channel=%d)\n", channel_);
        int rc = run_ctl(ctl_path_, "xos-stop");
        running_ = false;
        owner_ = 0;
        channel_ = 0;
        if (rc != 0)
            return {EIO, "airdropctl xos-stop failed rc=" + std::to_string(rc)};
        return {0, "stopped"};
    }

    std::string ctl_path_;
    bool running_ = false;
    uint64_t owner_ = 0;
    int channel_ = 0;
};

class BinderService {
public:
    explicit BinderService(XosSession &session, bool enforce_uid = true)
        : session_(session), enforce_uid_(enforce_uid)
    {
        recipient_ = AIBinder_DeathRecipient_new(on_death);
        if (recipient_)
            AIBinder_DeathRecipient_setOnUnlinked(recipient_, on_unlinked);
    }

    ~BinderService()
    {
        if (recipient_)
            AIBinder_DeathRecipient_delete(recipient_);
    }

    AIBinder *create()
    {
        if (!recipient_)
            return nullptr;
        static AIBinder_Class *clazz =
            AIBinder_Class_define(DESCRIPTOR, on_create, on_destroy, transact);
        return clazz ? AIBinder_new(clazz, this) : nullptr;
    }

private:
    static constexpr uid_t kAidRoot = 0;
    static constexpr uid_t kAidSystem = 1000;
    static constexpr uid_t kUserOffset = 100000;
    static constexpr const char *kMiSharePkg = "com.miui.mishare.connectivity";

    struct Cookie {
        BinderService *service;
        uint64_t generation;
    };

    static uid_t lookup_mishare_app_id()
    {
        FILE *fp = std::fopen("/data/system/packages.list", "r");
        if (!fp)
            return static_cast<uid_t>(-1);
        char line[512];
        uid_t found = static_cast<uid_t>(-1);
        while (std::fgets(line, sizeof(line), fp)) {
            char pkg[256] = {};
            unsigned long uid = 0;
            if (std::sscanf(line, "%255s %lu", pkg, &uid) == 2 &&
                std::strcmp(pkg, kMiSharePkg) == 0) {
                found = static_cast<uid_t>(uid % kUserOffset);
                break;
            }
        }
        std::fclose(fp);
        return found;
    }

    bool caller_allowed_locked(uid_t calling_uid)
    {
        if (!enforce_uid_)
            return true;
        if (calling_uid == kAidRoot)
            return true;
        uid_t app_id = calling_uid % kUserOffset;
        if (app_id == kAidSystem)
            return true;
        if (mishare_app_id_ != static_cast<uid_t>(-1) && app_id == mishare_app_id_)
            return true;
        // Refresh once from packages.list in case MiShare was installed/updated after startup.
        mishare_app_id_ = lookup_mishare_app_id();
        return mishare_app_id_ != static_cast<uid_t>(-1) && app_id == mishare_app_id_;
    }

    static void *on_create(void *args) { return args; }
    static void on_destroy(void *) {}
    static void on_unlinked(void *cookie) { delete static_cast<Cookie *>(cookie); }

    static void on_death(void *cookie)
    {
        auto *c = static_cast<Cookie *>(cookie);
        BinderService *svc = c->service;
        std::lock_guard<std::mutex> guard(svc->mutex_);
        if (svc->current_generation_ != c->generation)
            return;
        Result r = svc->session_.client_died(c->generation);
        if (!r)
            std::fprintf(stderr, "[xos_bridge] death cleanup failed: %s\n", r.msg.c_str());
        svc->clear_client(false);
    }

    void clear_client(bool unlink)
    {
        AIBinder *tok = token_;
        Cookie *c = cookie_;
        token_ = nullptr;
        cookie_ = nullptr;
        current_generation_ = 0;
        owner_uid_ = static_cast<uid_t>(-1);
        if (tok) {
            if (unlink)
                AIBinder_unlinkToDeath(tok, recipient_, c);
            AIBinder_decStrong(tok);
        }
    }

    Result handle_start(AIBinder *token, int channel, uid_t calling_uid)
    {
        if (!token)
            return {EINVAL, "client token must not be null"};
        if (channel != 6 && channel != 149)
            return {EOPNOTSUPP, "unsupported channel"};
        if (token_) {
            if (token == token_)
                return session_.start(current_generation_, channel);
            return {EBUSY, "another client owns the active session"};
        }
        if (session_.owns_resources())
            return {EBUSY, "previous session cleanup pending"};

        uint64_t gen = ++next_generation_;
        auto *cookie = new Cookie{this, gen};
        AIBinder_incStrong(token);
        token_ = token;
        cookie_ = cookie;
        current_generation_ = gen;
        owner_uid_ = calling_uid;

        binder_status_t linked = AIBinder_linkToDeath(token, recipient_, cookie);
        if (linked != STATUS_OK) {
            token_ = nullptr;
            cookie_ = nullptr;
            current_generation_ = 0;
            owner_uid_ = static_cast<uid_t>(-1);
            AIBinder_decStrong(token);
            delete cookie;
            return {EPIPE, "linkToDeath failed"};
        }

        Result r = session_.start(gen, channel);
        if (!session_.owns_resources())
            clear_client(true);
        return r;
    }

    static binder_status_t write_result(AParcel *out, const Result &r)
    {
        AStatus *st = r ? AStatus_newOk()
                        : AStatus_fromServiceSpecificErrorWithMessage(r.err, r.msg.c_str());
        binder_status_t rc = AParcel_writeStatusHeader(out, st);
        AStatus_delete(st);
        return rc;
    }

    static binder_status_t transact(AIBinder *binder, transaction_code_t code,
                                    const AParcel *in, AParcel *out)
    {
        auto *svc = static_cast<BinderService *>(AIBinder_getUserData(binder));
        if (code < 1 || code > 3)
            return STATUS_UNKNOWN_TRANSACTION;

        uid_t calling_uid = AIBinder_getCallingUid();
        {
            std::lock_guard<std::mutex> guard(svc->mutex_);
            if (!svc->caller_allowed_locked(calling_uid)) {
                std::fprintf(stderr, "[xos_bridge] denied transaction code=%u from uid=%u\n",
                             static_cast<unsigned>(code), static_cast<unsigned>(calling_uid));
                return STATUS_PERMISSION_DENIED;
            }
        }

        AIBinder *token = nullptr;
        int32_t channel = 0;
        if (code == 1) {
            binder_status_t rc = AParcel_readStrongBinder(in, &token);
            if (rc != STATUS_OK)
                return rc;
            rc = AParcel_readInt32(in, &channel);
            if (rc != STATUS_OK) {
                if (token)
                    AIBinder_decStrong(token);
                return rc;
            }
        }
        std::unique_ptr<AIBinder, decltype(&AIBinder_decStrong)> tok_guard(token, AIBinder_decStrong);
        if (AParcel_getDataPosition(in) != AParcel_getDataSize(in))
            return STATUS_BAD_VALUE;

        std::lock_guard<std::mutex> guard(svc->mutex_);
        if (code == 1)
            return write_result(out, svc->handle_start(token, channel, calling_uid));
        if (code == 2) {
            if (svc->enforce_uid_ && svc->token_ && calling_uid != kAidRoot &&
                calling_uid != svc->owner_uid_) {
                std::fprintf(stderr, "[xos_bridge] denied stop from uid=%u (owner uid=%u)\n",
                             static_cast<unsigned>(calling_uid), static_cast<unsigned>(svc->owner_uid_));
                return write_result(out, {EPERM, "only the session owner or root may stop"});
            }
            Result r = svc->session_.stop();
            if (r)
                svc->clear_client(true);
            return write_result(out, r);
        }
        std::string st = svc->session_.status();
        binder_status_t rc = write_result(out, {0, "status"});
        return rc == STATUS_OK
            ? AParcel_writeString(out, st.c_str(), static_cast<int32_t>(st.size()))
            : rc;
    }

    XosSession &session_;
    bool enforce_uid_ = true;
    std::mutex mutex_;
    AIBinder_DeathRecipient *recipient_ = nullptr;
    AIBinder *token_ = nullptr;
    Cookie *cookie_ = nullptr;
    uint64_t next_generation_ = 0;
    uint64_t current_generation_ = 0;
    uid_t owner_uid_ = static_cast<uid_t>(-1);
    uid_t mishare_app_id_ = static_cast<uid_t>(-1);
};

bool read_string(void *storage, int32_t length, char **buffer)
{
    if (length <= 0)
        return false;
    auto *val = static_cast<std::string *>(storage);
    val->resize(static_cast<size_t>(length - 1));
    *buffer = val->data();
    return true;
}

int wire_selftest(XosSession &session)
{
    BinderService svc(session, /*enforce_uid=*/false);
    std::unique_ptr<AIBinder, decltype(&AIBinder_decStrong)> binder(svc.create(), AIBinder_decStrong);
    if (!binder)
        return 1;
    for (transaction_code_t code : {1U, 2U, 3U}) {
        AParcel *req = nullptr;
        AParcel *rep = nullptr;
        if (AIBinder_prepareTransaction(binder.get(), &req) != STATUS_OK)
            return 2;
        if (code == 1 && (AParcel_writeStrongBinder(req, nullptr) != STATUS_OK ||
                          AParcel_writeInt32(req, 149) != STATUS_OK)) {
            AParcel_delete(req);
            return 3;
        }
        binder_status_t rc = AIBinder_transact(binder.get(), code, &req, &rep, 0);
        if (rc != STATUS_OK || !rep)
            return 4;
        AStatus *st = nullptr;
        if (AParcel_readStatusHeader(rep, &st) != STATUS_OK)
            return 5;
        bool ok = (code == 1) ? (AStatus_getServiceSpecificError(st) == EINVAL) : AStatus_isOk(st);
        AStatus_delete(st);
        if (code == 3) {
            std::string val;
            ok = ok && AParcel_readString(rep, &val, read_string) == STATUS_OK && val == "STOPPED";
        }
        AParcel_delete(rep);
        if (!ok)
            return 6;
    }
    std::printf("{\"wire_selftest\":true,\"instance\":\"%s\",\"transactions\":[1,2,3]}\n", INSTANCE);
    return 0;
}

} // namespace

int main(int argc, char **argv)
{
    const char *ctl_env = std::getenv("AIRDROPCTL_BIN");
    std::string ctl_path = (ctl_env && ctl_env[0]) ? ctl_env : DEFAULT_CTL;
    XosSession session(ctl_path);

    if (argc == 2 && std::strcmp(argv[1], "--wire-selftest") == 0)
        return wire_selftest(session);

    if (argc >= 2 && std::strcmp(argv[1], "--serve") != 0) {
        std::fprintf(stderr, "usage: %s [--serve | --wire-selftest]\n", argv[0]);
        return 2;
    }

    BinderService svc(session);
    AIBinder *binder = svc.create();

    using AddServiceFn = binder_exception_t (*)(AIBinder *, const char *);
    using SetThreadsFn = bool (*)(uint32_t);
    using PoolFn = void (*)();

    auto add_service = reinterpret_cast<AddServiceFn>(dlsym(RTLD_DEFAULT, "AServiceManager_addService"));
    auto set_threads = reinterpret_cast<SetThreadsFn>(dlsym(RTLD_DEFAULT, "ABinderProcess_setThreadPoolMaxThreadCount"));
    auto start_pool = reinterpret_cast<PoolFn>(dlsym(RTLD_DEFAULT, "ABinderProcess_startThreadPool"));
    auto join_pool = reinterpret_cast<PoolFn>(dlsym(RTLD_DEFAULT, "ABinderProcess_joinThreadPool"));

    if (!binder || !add_service || !set_threads || !start_pool || !join_pool) {
        std::fprintf(stderr, "[xos_bridge] libbinder_ndk symbols unavailable\n");
        if (binder)
            AIBinder_decStrong(binder);
        return 5;
    }

    if (!set_threads(4)) {
        AIBinder_decStrong(binder);
        return 5;
    }

    if (add_service(binder, INSTANCE) != EX_NONE) {
        std::fprintf(stderr, "[xos_bridge] AServiceManager_addService(%s) failed\n", INSTANCE);
        AIBinder_decStrong(binder);
        return 6;
    }

    std::fprintf(stderr, "[xos_bridge] registered %s (ctl=%s)\n", INSTANCE, ctl_path.c_str());
    start_pool();
    join_pool();
    std::_Exit(7);
}
