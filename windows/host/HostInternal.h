#pragma once
#include "DirectNetwork.h"
#include "Session.h"
#include "HostPrefs.h"
#include "Transfer.h"
#include "TailHTTP.h"
#include "SmallContainers.h"
#include <functional>

namespace tv::host_detail {
using Req = http::Request;
using Res = http::Response;
struct Active { std::string owner, displayID, hostIP; bool direct = false; std::shared_ptr<Session> session; std::string peer, deviceId; };
// Loopback address used when the host runs under the test fixture.
struct HostNet { std::string ip; };
using SessionMap = tv::FlatMap<std::string, Active>;
void reply(Res& res, const MutJsonDoc& body, int status = 200);
void replyEmpty(Res& res, int status = 200);
void replyError(Res& res, std::string_view msg, int status = 400);
void replyCodeError(Res& res, std::string_view msg, std::string_view code, int status = 400);
JsonDoc parseBody(const std::string& text);
std::string peerIP(const Req& req);
std::string directPeerIP(const Req& req);
std::string directOwner(const Req& req);
bool isDirectAuthorized(const Req& req, const DirectConfig& cfg);
void registerSessionRoutes(http::Server& srv, bool isDirect, const bool& test,
                           const std::function<bool(const Req&)>& local,
                           const std::function<std::vector<Display>()>& available,
                           std::mutex& mutex, HostNet& net, Rtc& rtc, Transfer& transfer,
                           SessionMap& sessions, DirectConfig& directCfg,
                           std::string& lastSessionError, uint64_t& lastSessionErrorAtMs,
                           std::optional<std::chrono::steady_clock::time_point>& idleSince);
void registerCommonRoutes(http::Server& srv, bool isDirect, const bool& test,
                          const bool& physicalModes, const std::wstring& web,
                          const std::function<bool(const Req&)>& local,
                          const std::function<std::vector<Display>()>& available,
                          std::mutex& mutex, HostNet& net, Rtc& rtc, Transfer& transfer,
                          SessionMap& sessions, DirectConfig& directCfg,
                          std::string& directError, std::string& lastSessionError,
                          uint64_t& lastSessionErrorAtMs, bool& restorePending,
                          std::optional<std::chrono::steady_clock::time_point>& idleSince);
} // namespace tv::host_detail
