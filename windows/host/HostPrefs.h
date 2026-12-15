#pragma once
#include "Json.h"
#include <string>

namespace tv {
std::string deviceName();
std::string deviceType();
bool launchAtLogin();
void ensureDefaultLaunchAtLogin();
std::string resolvedLanguage();
bool saveSettings(JsonVal, std::string* err = nullptr);
std::wstring executableDirectory();
} // namespace tv
