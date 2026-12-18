package dev.rupom.lanremote

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*
import org.json.JSONObject

class Updates(private val activity: AppCompatActivity) {
    private val prefs = activity.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val repo = "https://github.com/rupom365/LanRemote"
    private val day = 86_400_000L
    private var busy = false
    private data class Release(val version: String, val name: String, val hash: String)

    fun schedule() {
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                delay(3500)
                while (isActive) {
                    if (activity.hasWindowFocus() &&
                        System.currentTimeMillis()-prefs.getLong("last",0) !in 0 until day) check(false)
                    delay(3600000)
                }
            }
        }
    }

    private fun notice(text: String) = Toast.makeText(activity,text,Toast.LENGTH_LONG).show()
    private fun open(intent: Intent) {
        try { activity.startActivity(intent) }
        catch (_: android.content.ActivityNotFoundException) { notice("No app can open this link or file.") }
        catch (_: SecurityException) { notice("Your device blocked this action.") }
    }
    fun about() {
        MaterialAlertDialogBuilder(activity).setTitle("About LanRemote")
            .setMessage("Version "+BuildConfig.VERSION_NAME+"\n\n"+repo+
                "\n\nBased on TailRemote by Lewis Orton and contributors · AGPL-3.0\n\nChecks GitHub daily while Computers is open.")
            .setPositiveButton("Check for updates") { _,_->check(true) }
            .setNeutralButton("GitHub") { _,_->open(Intent(Intent.ACTION_VIEW, Uri.parse(repo))) }
            .setNegativeButton("Close",null).show()
    }

    private fun <T> fetch(address: String, read: (java.io.InputStream) -> T): T {
        val connection = URL(address).openConnection() as HttpsURLConnection
        try {
            connection.setRequestProperty("User-Agent","LanRemote-Updater")
            connection.connectTimeout = 10000
            connection.readTimeout = 25000
            require(connection.responseCode == 200)
            return connection.inputStream.use(read)
        } finally { connection.disconnect() }
    }

    private fun latest(): Release {
        val doc=fetch("https://api.github.com/repos/rupom365/LanRemote/releases/latest") {
            JSONObject(it.bufferedReader().readText())
        }
        val tag=doc.getString("tag_name")
        require(!doc.getBoolean("draft") && !doc.getBoolean("prerelease") &&
            tag.matches(Regex("""v\d{1,6}\.\d{1,6}\.\d{1,6}""")))
        val version=tag.drop(1)
        val name="LanRemote-$version-android-universal.apk"
        val assets=doc.getJSONArray("assets")
        val files=(0 until assets.length()).map { assets.getJSONObject(it) }
            .filter { it.optString("state")=="uploaded" }.associateBy { it.getString("name") }
        require("SHA256SUMS.txt" in files)
        val digest=files.getValue(name).getString("digest")
        require(digest.matches(Regex("sha256:[a-f0-9]{64}")))
        return Release(version,name,digest.substringAfter(':'))
    }

    private fun newer(version: String): Boolean {
        val current=BuildConfig.VERSION_NAME.split('.').map { it.toInt() }
        version.split('.').forEachIndexed { i,part ->
            if (part.toInt()!=current[i]) return part.toInt()>current[i]
        }
        return false
    }

    private fun check(manual: Boolean) {
        if (busy) { if (manual) notice("An update check or download is already running."); return }
        busy=true
        if (manual) notice("Checking GitHub for updates…")
        activity.lifecycleScope.launch {
            try {
                val r=withContext(Dispatchers.IO){ latest() }
                if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                    (!manual && !activity.hasWindowFocus())) return@launch
                val now=System.currentTimeMillis()
                prefs.edit().putLong("last",now).apply()
                if (!newer(r.version)) {
                    if (manual) notice("LanRemote is up to date.")
                    return@launch
                }
                if (!manual && prefs.getLong(r.version,0)-now in 1..7*day) return@launch
                MaterialAlertDialogBuilder(activity).setTitle("LanRemote "+r.version+" is available")
                    .setMessage("Download the signed universal APK from GitHub? Android will ask before installing. Ignore pauses reminders for this version for 7 days.")
                    .setPositiveButton("Download") { _,_->download(r) }
                    .setNegativeButton("Ignore") { _,_->prefs.edit().putLong(r.version,System.currentTimeMillis()+7*day).apply() }
                    .show()
            } catch (e:CancellationException) { throw e }
            catch (_:Exception) { if(manual) notice("Could not check GitHub. Try again later.") }
            finally { busy=false }
        }
    }

    @Suppress("DEPRECATION")
    private fun verifiedFile(r: Release): File {
        val dir=File(activity.cacheDir,"updates").apply { mkdirs() }
        val file=File.createTempFile("LanRemote-", ".apk",dir)
        try {
            val sha=MessageDigest.getInstance("SHA-256")
            fetch("$repo/releases/download/v"+r.version+"/"+r.name) { source ->
                file.outputStream().use { out ->
                    val buf=ByteArray(65536)
                    var total=0L
                    while (true) {
                        val n=source.read(buf)
                        if (n<0) break
                        total+=n
                        require(total<=64L*1024*1024)
                        sha.update(buf,0,n)
                        out.write(buf,0,n)
                    }
                }
            }
            require(sha.digest().joinToString("") { "%02x".format(it) }==r.hash)
            val pm=activity.packageManager
            val apk=requireNotNull(pm.getPackageArchiveInfo(file.path,PackageManager.GET_SIGNATURES))
            val installed=pm.getPackageInfo(activity.packageName,PackageManager.GET_SIGNATURES)
            require(apk.packageName==activity.packageName && apk.versionCode>BuildConfig.VERSION_CODE &&
                apk.versionName==r.version && !apk.signatures.isNullOrEmpty() &&
                apk.signatures.contentEquals(installed.signatures))
            return file
        } catch (e:Exception) { file.delete(); throw e }
    }

    private fun download(r: Release) {
        if (busy) return
        busy=true
        notice("Downloading and verifying the update…")
        activity.lifecycleScope.launch {
            try {
                val file=withContext(Dispatchers.IO){ verifiedFile(r) }
                activity.lifecycle.withResumed {
                    val uri=FileProvider.getUriForFile(activity,activity.packageName+".updates",file)
                    open(Intent(Intent.ACTION_VIEW).setDataAndType(uri,"application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                }
            } catch (e:CancellationException) { throw e }
            catch (_:Exception) { notice("Could not download or verify this update. Check GitHub under About.") }
            finally { busy=false }
        }
    }
}
