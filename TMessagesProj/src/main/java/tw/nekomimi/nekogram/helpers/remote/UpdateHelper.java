package tw.nekomimi.nekogram.helpers.remote;

import android.os.Build;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildConfig;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import tw.nekomimi.nekogram.NekoXConfig;

public class UpdateHelper extends BaseRemoteHelper {
    private static final String RELEASES_API = "https://api.github.com/repos/anglesgirl/Nagram/releases?per_page=100";
    private static final String CACHE_BODY_KEY = "github_releases_body_v1";
    private static final String CACHE_ETAG_KEY = "github_releases_etag_v1";
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 15000;
    private static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;
    private static final Pattern PACKAGE_PATTERN = Pattern.compile("(?im)(?:包名(?:\\s*(?:仍是|是|为))?|package(?:\\s*name)?|application\\s*id)\\s*[:：=]?\\s*([A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+)");
    private static final Pattern VERSION_CODE_PATTERN = Pattern.compile("(?i)(?:version\\s*code|versionCode|vc)\\s*[:：=]?\\s*(\\d+)");
    private static final Pattern INSTALLABLE_PATTERN = Pattern.compile("(?i)(?:可(?:以)?(?:直接)?覆盖(?:安装|装(?:上一版)?)|支持(?:直接)?覆盖安装|可直接安装|installable(?:\\s+update)?|can\\s+be\\s+installed\\s+over|safe\\s+to\\s+install|Installable\\s*[:：=]\\s*(?:yes|true))");
    private static final Pattern NOT_INSTALLABLE_PATTERN = Pattern.compile("(?i)(?:勿[^\\n]{0,24}(?:安装|装真机|真机)|不要[^\\n]{0,24}(?:安装|装真机)|禁止[^\\n]{0,24}(?:安装|装真机|真机)|仅[^\\n]{0,20}(?:诊断|测试|Redroid)|不可(?:直接)?(?:覆盖)?安装|不(?:可以|能)(?:直接)?(?:覆盖)?安装|不支持(?:直接)?覆盖安装|无法安装|uninstallable|(?:diagnostic|test)[ -]?only|not for (?:real )?devices?|do not install|not\\s+installable|installable\\s*[:：=]\\s*(?:no|false))");

    private static final class InstanceHolder {
        private static final UpdateHelper instance = new UpdateHelper();
    }

    public static UpdateHelper getInstance() {
        return InstanceHolder.instance;
    }

    @Override
    protected void onError(String text, Delegate delegate) {
        delegate.onTLResponse(null, text);
    }

    @Override
    protected String getTag() {
        return NekoXConfig.autoUpdateReleaseChannel >= 2 ? "updatetest" : "updatev2";
    }

    public void checkNewVersionAvailable(Delegate delegate) {
        checkNewVersionAvailable(delegate, false, false);
    }

    public void checkNewVersionAvailable(Delegate delegate, boolean updateAlways) {
        checkNewVersionAvailable(delegate, updateAlways, false);
    }

    public void checkNewVersionAvailable(Delegate delegate, boolean updateAlways, boolean manualCheck) {
        // updateAlways is intentionally ignored: it must never bypass the release eligibility checks.
        Utilities.externalNetworkQueue.postRunnable(() -> {
            try {
                JSONArray releases = new JSONArray(fetchReleasesJson());
                TLRPC.TL_help_appUpdate update = findEligibleUpdate(releases, manualCheck);
                AndroidUtilities.runOnUIThread(() -> delegate.onTLResponse(update, null));
            } catch (Exception e) {
                FileLog.e(e);
                String error = TextUtils.isEmpty(e.getMessage()) ? "GitHub Releases 检查失败。" : "GitHub Releases 检查失败：" + e.getMessage();
                AndroidUtilities.runOnUIThread(() -> delegate.onTLResponse(null, error));
            }
        });
    }

    private String fetchReleasesJson() throws IOException {
        String cachedBody = preferences.getString(CACHE_BODY_KEY, null);
        String cachedEtag = preferences.getString(CACHE_ETAG_KEY, null);
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL(RELEASES_API).openConnection();
                connection.setRequestMethod("GET");
                connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
                connection.setReadTimeout(READ_TIMEOUT_MS);
                connection.setUseCaches(false);
                connection.setRequestProperty("Accept", "application/vnd.github+json");
                connection.setRequestProperty("User-Agent", "Nagram-Android-UpdateChecker");
                connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
                if (attempt == 0 && !TextUtils.isEmpty(cachedEtag)) {
                    connection.setRequestProperty("If-None-Match", cachedEtag);
                }

                int status = connection.getResponseCode();
                if (status == HttpURLConnection.HTTP_NOT_MODIFIED) {
                    if (!TextUtils.isEmpty(cachedBody)) {
                        return cachedBody;
                    }
                    preferences.edit().remove(CACHE_ETAG_KEY).apply();
                    continue;
                }
                if (status != HttpURLConnection.HTTP_OK) {
                    String detail = readStream(connection.getErrorStream());
                    String message = "GitHub API 返回 HTTP " + status;
                    if (status == 403 || status == 429) {
                        message += "（可能触发请求限流，请稍后重试）";
                    }
                    if (!TextUtils.isEmpty(detail)) {
                        try {
                            String apiMessage = new JSONObject(detail).optString("message");
                            if (!TextUtils.isEmpty(apiMessage)) {
                                message += "：" + apiMessage;
                            }
                        } catch (JSONException ignored) {
                            message += "：" + detail;
                        }
                    }
                    throw new IOException(message);
                }

                String body = readStream(connection.getInputStream());
                if (TextUtils.isEmpty(body)) {
                    throw new IOException("GitHub API 返回了空的 Releases 列表。");
                }
                String etag = connection.getHeaderField("ETag");
                var editor = preferences.edit().putString(CACHE_BODY_KEY, body);
                if (!TextUtils.isEmpty(etag)) {
                    editor.putString(CACHE_ETAG_KEY, etag);
                } else {
                    editor.remove(CACHE_ETAG_KEY);
                }
                editor.apply();
                return body;
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
        }
        throw new IOException("GitHub API 返回 304，但本地没有可用的 Releases 缓存；请重试。");
    }

    private String readStream(InputStream input) throws IOException {
        if (input == null) {
            return "";
        }
        try (InputStream stream = input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int total = 0;
            int count;
            while ((count = stream.read(buffer)) != -1) {
                total += count;
                if (total > MAX_RESPONSE_BYTES) {
                    throw new IOException("GitHub API 响应超过 4 MiB，已停止读取。");
                }
                output.write(buffer, 0, count);
            }
            return output.toString(StandardCharsets.UTF_8.name());
        }
    }

    private TLRPC.TL_help_appUpdate findEligibleUpdate(JSONArray releases, boolean manualCheck) throws JSONException {
        int channel = NekoXConfig.autoUpdateReleaseChannel;
        if (!manualCheck && channel == 0) {
            return null;
        }

        String installedPackage = ApplicationLoader.applicationContext.getPackageName();
        Candidate best = null;
        for (int i = 0; i < releases.length(); i++) {
            JSONObject release = releases.optJSONObject(i);
            if (release == null || release.optBoolean("draft", false)) {
                continue;
            }
            boolean prerelease = release.optBoolean("prerelease", false);
            if (channel == 1 && prerelease) {
                continue;
            }

            String notes = release.optString("body", "");
            if (!isExplicitlyInstallable(notes)) {
                continue;
            }
            String declaredPackage = getDeclaredPackage(notes);
            if (declaredPackage == null || !installedPackage.equals(declaredPackage)) {
                continue;
            }
            Integer versionCode = getDeclaredVersionCode(notes);
            if (versionCode == null) {
                continue;
            }
            long publishedAt = parseGitHubTimestamp(release.optString("published_at", release.optString("created_at", "")));
            if (publishedAt <= 0 || !isNewerThanInstalled(versionCode, publishedAt)) {
                continue;
            }
            String version = release.optString("tag_name", "");
            if (TextUtils.isEmpty(version)) {
                continue;
            }
            JSONObject asset = findCompatibleAsset(release.optJSONArray("assets"));
            if (asset == null) {
                continue;
            }
            String downloadUrl = toMirroredAssetUrl(asset.optString("browser_download_url", ""));
            if (TextUtils.isEmpty(downloadUrl)) {
                continue;
            }
            if (best == null || versionCode > best.versionCode || versionCode == best.versionCode && publishedAt > best.publishedAt) {
                best = new Candidate(versionCode, publishedAt, version, trimReleaseNotes(notes), downloadUrl);
            }
        }

        if (best == null) {
            return null;
        }
        TLRPC.TL_help_appUpdate update = new TLRPC.TL_help_appUpdate();
        update.version = best.version;
        update.text = best.notes;
        update.entities = new ArrayList<>();
        update.can_not_skip = false;
        update.url = best.downloadUrl;
        update.flags |= 4;
        return update;
    }

    private boolean isExplicitlyInstallable(String notes) {
        return !TextUtils.isEmpty(notes)
                && !NOT_INSTALLABLE_PATTERN.matcher(notes).find()
                && INSTALLABLE_PATTERN.matcher(notes).find();
    }

    private String getDeclaredPackage(String notes) {
        Matcher matcher = PACKAGE_PATTERN.matcher(notes);
        String packageName = null;
        while (matcher.find()) {
            String found = matcher.group(1);
            if (packageName != null && !packageName.equals(found)) {
                return null;
            }
            packageName = found;
        }
        return packageName;
    }

    private Integer getDeclaredVersionCode(String notes) {
        Matcher matcher = VERSION_CODE_PATTERN.matcher(notes);
        Integer versionCode = null;
        while (matcher.find()) {
            try {
                int found = Integer.parseInt(matcher.group(1));
                if (versionCode != null && versionCode != found) {
                    return null;
                }
                versionCode = found;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return versionCode;
    }

    private long parseGitHubTimestamp(String value) {
        if (TextUtils.isEmpty(value)) {
            return 0;
        }
        String normalized = value.replaceFirst("\\.\\d+Z$", "Z");
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        format.setLenient(false);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        try {
            Date date = format.parse(normalized);
            return date == null ? 0 : date.getTime();
        } catch (ParseException ignored) {
            return 0;
        }
    }

    private boolean isNewerThanInstalled(int versionCode, long publishedAt) {
        return versionCode > BuildConfig.VERSION_CODE
                || versionCode == BuildConfig.VERSION_CODE && publishedAt > BuildConfig.BUILD_TIMESTAMP;
    }

    private JSONObject findCompatibleAsset(JSONArray assets) {
        if (assets == null) {
            return null;
        }
        for (String abi : Build.SUPPORTED_ABIS) {
            if (!"arm64-v8a".equals(abi) && !"armeabi-v7a".equals(abi)) {
                continue;
            }
            ArrayList<JSONObject> matches = new ArrayList<>();
            String suffix = "-" + abi + ".apk";
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.optJSONObject(i);
                if (asset == null) {
                    continue;
                }
                String name = asset.optString("name", "");
                if (name.startsWith("Nagram-") && name.endsWith(suffix)) {
                    matches.add(asset);
                }
            }
            if (matches.size() > 1) {
                return null;
            }
            if (matches.size() == 1) {
                return matches.get(0);
            }
        }
        return null;
    }

    private boolean isTrustedAssetUrl(String downloadUrl) {
        try {
            URI uri = new URI(downloadUrl);
            return "https".equalsIgnoreCase(uri.getScheme())
                    && "github.com".equalsIgnoreCase(uri.getHost())
                    && uri.getRawUserInfo() == null
                    && (uri.getPort() == -1 || uri.getPort() == 443)
                    && uri.getPath() != null
                    && uri.getPath().startsWith("/anglesgirl/Nagram/releases/download/");
        } catch (Exception ignored) {
            return false;
        }
    }

    private String toMirroredAssetUrl(String downloadUrl) {
        if (!isTrustedAssetUrl(downloadUrl)) {
            return null;
        }
        try {
            URI uri = new URI(downloadUrl);
            StringBuilder rewritten = new StringBuilder(uri.getScheme())
                    .append("://gh.anglesya.win");
            if (uri.getPort() != -1) {
                rewritten.append(':').append(uri.getPort());
            }
            rewritten.append(uri.getRawPath());
            if (uri.getRawQuery() != null) {
                rewritten.append('?').append(uri.getRawQuery());
            }
            if (uri.getRawFragment() != null) {
                rewritten.append('#').append(uri.getRawFragment());
            }
            return rewritten.toString();
        } catch (Exception ignored) {
            return null;
        }
    }

    private String trimReleaseNotes(String notes) {
        String trimmed = notes == null ? "" : notes.trim();
        if (trimmed.length() <= 4000) {
            return trimmed;
        }
        return trimmed.substring(0, 4000) + "…";
    }

    private static final class Candidate {
        final int versionCode;
        final long publishedAt;
        final String version;
        final String notes;
        final String downloadUrl;

        Candidate(int versionCode, long publishedAt, String version, String notes, String downloadUrl) {
            this.versionCode = versionCode;
            this.publishedAt = publishedAt;
            this.version = version;
            this.notes = notes;
            this.downloadUrl = downloadUrl;
        }
    }
}
