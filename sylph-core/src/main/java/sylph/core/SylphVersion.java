package sylph.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Provides the build version string embedded from the top-level {@code VERSION} file. */
public final class SylphVersion {

  private static final String FALLBACK = "0.1.0";
  private static final String CURRENT = loadVersion();

  private SylphVersion() {}

  public static String current() {
    return CURRENT;
  }

  private static String loadVersion() {
    try (InputStream in = SylphVersion.class.getResourceAsStream("/sylph/VERSION")) {
      if (in != null) {
        String text = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        if (!text.isEmpty()) {
          return text;
        }
      }
    } catch (IOException ignored) {
      // Fall back to default constant if resource lookup fails.
    }
    return FALLBACK;
  }
}
