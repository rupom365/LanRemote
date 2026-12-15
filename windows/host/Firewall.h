#pragma once
#include <string>

namespace tv {

bool ensureFirewallRules(const std::wstring& programPath = {});
bool removeFirewallRules();
// True when Windows Firewall already lets other devices reach this executable (TCP and UDP).
// Works without elevation.
bool firewallRulesPresent(const std::wstring& programPath = {});

} // namespace tv
