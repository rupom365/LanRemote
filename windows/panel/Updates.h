#pragma once
#include "AppInfo.h"
#include "HttpClient.h"
#include "I18n.h"
#include "Json.h"
#include "WinFs.h"
#include <array>
#include <ctime>
#include <shlobj.h>

namespace tv::updates {
constexpr wchar_t registry[] = L"Software\\LanRemote\\Updates";
constexpr wchar_t repo[] = L"https://github.com/rupom365/LanRemote";
constexpr wchar_t api[] = L"https://api.github.com/repos/rupom365/LanRemote/releases/latest";
constexpr long long day = 86400;

inline long long read(const wchar_t* key) {
    long long value = 0;
    DWORD size = sizeof(value);
    RegGetValueW(HKEY_CURRENT_USER, registry, key, RRF_RT_REG_QWORD, nullptr, &value, &size);
    return value;
}
inline void save(const wchar_t* key, long long value) {
    RegSetKeyValueW(HKEY_CURRENT_USER, registry, key, REG_QWORD, &value, sizeof(value));
}
inline bool due() {
    auto elapsed = std::time(nullptr) - read(L"Checked");
    return elapsed < 0 || elapsed >= day;
}
inline bool installed() {
    wchar_t path[32768]{}, dir[32768]{};
    if (!GetModuleFileNameW(nullptr, path, ARRAYSIZE(path))) return false;
    DWORD size = sizeof(dir);
    return RegGetValueW(HKEY_LOCAL_MACHINE, L"Software\\LanRemote", L"InstallLocation",
        RRF_RT_REG_SZ, nullptr, dir, &size) == ERROR_SUCCESS &&
        !_wcsicmp(fs::join(dir,L"LanRemote.exe").c_str(),path);
}
using Version = std::array<int,3>;
inline Version parse(std::string_view v) {
    Version result{};
    for (int i=0; i<3; ++i) {
        const auto pos=v.find('.');
        const auto part=v.substr(0,pos);
        if (part.empty() || part.size()>6 || (part.size()>1 && part[0]=='0') ||
            part.find_first_not_of("0123456789")!=part.npos || (i==2)!=(pos==v.npos)) return {};
        for (char ch:part) result[i]=result[i]*10+ch-'0';
        if (i<2) v.remove_prefix(pos+1);
    }
    return result;
}
struct Release {
    bool valid=false, newer=false, setup=false;
    std::wstring version, name;
    std::string hash;
};
inline Release latest() {
    std::string raw, error;
    if (!http::getString(api,raw,error,L"LanRemote-Updater")) return {};
    auto d=JsonDoc::parse(raw);
    auto tag=d["tag_name"].str();
    if (tag.empty() || tag.front()!='v' || d["draft"].boolean(true) || d["prerelease"].boolean(true)) return {};
    tag.erase(0,1);
    const auto version=parse(tag);
    if (version==Version{}) return {};
    Release r;
    r.version=i18n::toWide(tag);
    r.newer=version>parse(appinfo::currentVersion());
    r.setup=installed();
    const auto name="LanRemote-"+tag+"-windows-"+(sizeof(void*)==8?"x64":"x86")+(r.setup?"-setup.exe":".zip");
    r.name=i18n::toWide(name);
    bool complete=false;
    d["assets"].forEachArray([&](JsonVal a) {
        if (a.str("state")!="uploaded") return;
        if (a.str("name")=="SHA256SUMS.txt") complete=true;
        if (a.str("name")==name) r.hash=a.str("digest");
    });
    if (!complete || r.hash.size()!=71 || r.hash.substr(0,7)!="sha256:" ||
        r.hash.find_first_not_of("0123456789abcdef",7)!=std::string::npos) return {};
    r.hash.erase(0,7);
    r.valid=true;
    return r;
}
inline std::wstring download(const Release& r) {
    PWSTR downloads=nullptr;
    if (FAILED(SHGetKnownFolderPath(FOLDERID_Downloads,0,nullptr,&downloads))) return {};
    GUID id{};
    wchar_t suffix[40]{};
    auto dir=std::wstring(downloads);
    CoTaskMemFree(downloads);
    if (FAILED(CoCreateGuid(&id)) || !StringFromGUID2(id,suffix,40)) return {};
    dir=fs::join(dir,L"LanRemote-"+r.version+L"-"+std::wstring(suffix+1,8));
    if (!CreateDirectoryW(dir.c_str(),nullptr)) return {};
    auto path=fs::join(dir,r.name);
    auto url=std::wstring(repo)+L"/releases/download/v"+r.version+L"/"+r.name;
    std::string error;
    if (!http::downloadFile(url,path,error,L"LanRemote-Updater",32*1024*1024) ||
        appinfo::computeFileSha256(path)!=r.hash) {
        DeleteFileW(path.c_str()); RemoveDirectoryW(dir.c_str()); return {};
    }
    return path;
}
}
