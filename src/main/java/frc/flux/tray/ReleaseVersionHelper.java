package frc.flux.tray;

import frc.flux.tray.GitHubReleaseUpdater.ReleaseInfo;
import frc.lib.fluxfig.FluxJson;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/**
 * SemVer comparison, running JAR version/path discovery, SHA-256 verification, and {@link FluxJson}
 * GitHub Release payload parsing shared by {@link GitHubReleaseUpdater} and {@code --self-test}.
 */
public final class ReleaseVersionHelper {

  public static final String FALLBACK_VERSION = "2027.1.0";
  private static final Pattern SHA256_HEX_PATTERN = Pattern.compile("\\b([0-9a-fA-F]{64})\\b");

  private ReleaseVersionHelper() {}

  /** Returns the running {@code FluxTray.jar} manifest {@code Implementation-Version}. */
  public static String detectCurrentVersion() {
    String prop = System.getProperty("flux.version");
    if (prop != null && !prop.isBlank()) {
      return normalizeVersion(prop);
    }
    Package pkg = FluxTrayMain.class.getPackage();
    if (pkg != null
        && pkg.getImplementationVersion() != null
        && !pkg.getImplementationVersion().isBlank()) {
      return normalizeVersion(pkg.getImplementationVersion());
    }
    return FALLBACK_VERSION;
  }

  /**
   * Resolves the live {@code .jar} path when launched via {@code java -jar}, or empty if exploded.
   */
  public static Optional<Path> resolveRunningJarPath() {
    try {
      CodeSource cs = FluxTrayMain.class.getProtectionDomain().getCodeSource();
      if (cs == null || cs.getLocation() == null) {
        return Optional.empty();
      }
      Path p = Path.of(cs.getLocation().toURI()).toAbsolutePath().normalize();
      if (Files.isRegularFile(p)
          && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
        return Optional.of(p);
      }
    } catch (URISyntaxException | RuntimeException ignored) {
    }
    return Optional.empty();
  }

  /** Strips leading {@code v} and whitespace from a release tag/version string. */
  public static String normalizeVersion(String raw) {
    if (raw == null) {
      return "";
    }
    String s = raw.trim();
    if (s.startsWith("v") || s.startsWith("V")) {
      s = s.substring(1).trim();
    }
    return s;
  }

  /**
   * Returns {@code true} strictly when {@code candidateVersion} is newer than {@code
   * currentVersion}.
   */
  public static boolean isNewerVersion(String currentVersion, String candidateVersion) {
    String cur = stripBuildMetadata(normalizeVersion(currentVersion));
    String cand = stripBuildMetadata(normalizeVersion(candidateVersion));
    if (cand.isEmpty() || cur.equalsIgnoreCase(cand)) {
      return false;
    }
    int[] curNums = parseNumericCore(cur);
    int[] candNums = parseNumericCore(cand);
    int maxLen = Math.max(curNums.length, candNums.length);
    for (int i = 0; i < maxLen; i++) {
      int a = i < curNums.length ? curNums[i] : 0;
      int b = i < candNums.length ? candNums[i] : 0;
      if (b != a) {
        return b > a;
      }
    }
    String curSuffix = extractPreReleaseSuffix(cur);
    String candSuffix = extractPreReleaseSuffix(cand);
    if (curSuffix == null && candSuffix == null) {
      return false;
    }
    if (curSuffix != null && candSuffix == null) {
      return true;
    }
    if (curSuffix == null) {
      return false;
    }
    return comparePreReleaseSuffix(candSuffix, curSuffix) > 0;
  }

  /** Parses the GitHub {@code /releases/latest} JSON response using {@link FluxJson}. */
  public static Optional<ReleaseInfo> parseLatestReleaseJson(String json) {
    if (json == null || json.isBlank()) {
      return Optional.empty();
    }
    Map<String, String> top;
    try {
      top = FluxJson.parseFlatObject(json);
    } catch (IllegalArgumentException malformed) {
      return Optional.empty();
    }
    String tag = top.get("tag_name");
    if (tag == null || tag.isBlank()) {
      return Optional.empty();
    }
    boolean draft = "true".equalsIgnoreCase(top.get("draft"));
    boolean prerelease = "true".equalsIgnoreCase(top.get("prerelease"));
    String jarUrl = null;
    String shaUrl = null;
    String assetsRaw = top.get("assets");
    if (assetsRaw != null && assetsRaw.trim().startsWith("[")) {
      for (String assetObj : splitTopLevelObjectsInArray(assetsRaw)) {
        Map<String, String> fields;
        try {
          fields = FluxJson.parseFlatObject(assetObj);
        } catch (IllegalArgumentException malformed) {
          continue;
        }
        String name = FluxJson.optionalString(fields, "name", "");
        String url = FluxJson.optionalString(fields, "browser_download_url", "");
        if (GitHubReleaseUpdater.JAR_ASSET_NAME.equalsIgnoreCase(name)) {
          jarUrl = url;
        } else if (GitHubReleaseUpdater.SHA256_ASSET_NAME.equalsIgnoreCase(name)) {
          shaUrl = url;
        }
      }
    }
    return Optional.of(
        new ReleaseInfo(tag.trim(), normalizeVersion(tag), draft, prerelease, jarUrl, shaUrl));
  }

  public static String parseSha256Digest(String text) {
    if (text == null || text.isBlank()) {
      return null;
    }
    Matcher m = SHA256_HEX_PATTERN.matcher(text.trim());
    return m.find() ? m.group(1).toLowerCase(Locale.ROOT) : null;
  }

  public static String sha256Hex(byte[] bytes) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      byte[] digest = md.digest(bytes);
      StringBuilder sb = new StringBuilder(64);
      for (byte b : digest) {
        sb.append(String.format(Locale.US, "%02x", b));
      }
      return sb.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  public static void verifyJarArchiveStructure(Path jarFile) throws IOException {
    try (ZipFile zf = new ZipFile(jarFile.toFile())) {
      if (zf.getEntry("META-INF/MANIFEST.MF") == null) {
        throw new IOException("Downloaded JAR is missing META-INF/MANIFEST.MF");
      }
      if (zf.getEntry("frc/flux/tray/FluxTrayMain.class") == null) {
        throw new IOException("Downloaded JAR is missing frc/flux/tray/FluxTrayMain.class");
      }
    }
  }

  static List<String> splitTopLevelObjectsInArray(String arrayJson) {
    List<String> objects = new ArrayList<>();
    int openBracket = arrayJson.indexOf('[');
    if (openBracket < 0) {
      return objects;
    }
    int depth = 0;
    int objStart = -1;
    boolean inQuotes = false;
    boolean escaped = false;
    for (int i = openBracket + 1; i < arrayJson.length(); i++) {
      char c = arrayJson.charAt(i);
      if (escaped) {
        escaped = false;
        continue;
      }
      if (inQuotes) {
        if (c == '\\') {
          escaped = true;
        } else if (c == '"') {
          inQuotes = false;
        }
        continue;
      }
      if (c == '"') {
        inQuotes = true;
      } else if (c == '{') {
        if (depth == 0) {
          objStart = i;
        }
        depth++;
      } else if (c == '}') {
        depth--;
        if (depth == 0 && objStart >= 0) {
          objects.add(arrayJson.substring(objStart, i + 1));
          objStart = -1;
        }
      } else if (c == ']' && depth == 0) {
        break;
      }
    }
    return objects;
  }

  private static String stripBuildMetadata(String normalized) {
    int plus = normalized.indexOf('+');
    return plus >= 0 ? normalized.substring(0, plus).trim() : normalized;
  }

  private static String extractPreReleaseSuffix(String stripped) {
    int dash = stripped.indexOf('-');
    if (dash < 0 || dash + 1 >= stripped.length()) {
      return null;
    }
    return stripped.substring(dash + 1);
  }

  private static int comparePreReleaseSuffix(String a, String b) {
    String[] aTokens = a.split("[.-]");
    String[] bTokens = b.split("[.-]");
    int minLen = Math.min(aTokens.length, bTokens.length);
    for (int i = 0; i < minLen; i++) {
      String ta = aTokens[i];
      String tb = bTokens[i];
      if (isAsciiDigits(ta) && isAsciiDigits(tb)) {
        int cmp = compareUnsignedNumericStrings(ta, tb);
        if (cmp != 0) {
          return cmp;
        }
      } else {
        int cmp = ta.compareToIgnoreCase(tb);
        if (cmp != 0) {
          return cmp;
        }
      }
    }
    return Integer.compare(aTokens.length, bTokens.length);
  }

  private static boolean isAsciiDigits(String s) {
    if (s == null || s.isEmpty()) {
      return false;
    }
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < '0' || c > '9') {
        return false;
      }
    }
    return true;
  }

  private static int compareUnsignedNumericStrings(String a, String b) {
    String na = stripLeadingZeros(a);
    String nb = stripLeadingZeros(b);
    if (na.length() != nb.length()) {
      return Integer.compare(na.length(), nb.length());
    }
    return na.compareTo(nb);
  }

  private static String stripLeadingZeros(String digits) {
    int idx = 0;
    while (idx + 1 < digits.length() && digits.charAt(idx) == '0') {
      idx++;
    }
    return digits.substring(idx);
  }

  private static int[] parseNumericCore(String normalized) {
    String stripped = stripBuildMetadata(normalized);
    String core = stripped.contains("-") ? stripped.substring(0, stripped.indexOf('-')) : stripped;
    String[] parts = core.split("\\.");
    int[] nums = new int[parts.length];
    for (int i = 0; i < parts.length; i++) {
      String digits = parts[i].replaceAll("[^0-9]", "");
      if (!digits.isEmpty()) {
        try {
          nums[i] = Integer.parseInt(digits);
        } catch (NumberFormatException ignored) {
          nums[i] = 0;
        }
      }
    }
    return nums;
  }
}
