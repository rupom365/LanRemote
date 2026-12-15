#pragma once
#include <string>

namespace tv::appinfo {

// Reads FILEVERSION from the current executable's version resource (fallback "1.0.0").
std::string currentVersion();

// Computes lowercase 64-hex SHA-256 of a file using Windows CNG (BCrypt).
std::string computeFileSha256(const std::wstring& filePath);

// Checks whether a PE file has a valid Authenticode signature via WinVerifyTrust.
bool isAuthenticodeSigned(const std::wstring& filePath);

} // namespace tv::appinfo
