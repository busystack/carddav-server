package org.busystack.carddav;

import static org.busystack.carddav.Contact.invalid;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** RFC 9555 §§3.2–3.3. Check the metadata without constructing or applying a JSContact patch. */
final class ConversionMetadata {
  private static final JsonMapper JSON = JsonMapper.builder()
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
          DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build();

  private final TreeSet<String> paths=new TreeSet<>();

  void validate(Contact.Field field, Map<String,List<String>> params) {
    if (field.name().equals("JSPROP")) {
      String pointer = single(params, "JSPTR");
      // Resolve only metadata structure. No JSContact object is built or modified.
      for (int i = 0; i < pointer.length(); i++) {
        if (pointer.charAt(i) != '~') continue;
        if (++i == pointer.length() || "01".indexOf(pointer.charAt(i)) < 0) throw invalid();
      }
      registerPath(pointer);
      compactJson(field.value());
    } else if (params.containsKey("JSPTR")) throw invalid();
    if (!params.containsKey("JSCOMPS")) return;
    if (!field.name().equals("N") && !field.name().equals("ADR")) throw invalid();
    positions(field, single(params, "JSCOMPS"));
  }

  // RFC 9555 §3.2.1 and RFC 9553 §1.4.3. The same target, or an ancestor
  // and descendant, cannot both appear in a patch. Keep ~1 encoded inside
  // a token. Terminating paths with slash makes "a" distinct from "ab".
  private void registerPath(String pointer) {
    String path=pointer.startsWith("/") ? pointer.substring(1) : pointer;
    if (path.startsWith("name/components/")
        || path.matches("(?s)addresses/[^/]+/components/.*")
        || path.matches("(?s)organizations/[^/]+/units/.*")
        || path.matches("(?s)anniversaries/[^/]+/place/components/.*"))
      throw invalid();
    path+="/";
    String before=paths.floor(path),after=paths.ceiling(path);
    if (before!=null && path.startsWith(before) || after!=null && after.startsWith(path)) throw invalid();
    paths.add(path);
  }

  private static String single(Map<String,List<String>> params, String key) {
    var values = params.getOrDefault(key, List.of());
    if (values.size() != 1) throw invalid();
    return values.getFirst();
  }

  private static void compactJson(String value) {
    // Remove exactly one layer of vCard TEXT escaping, keeping JSON string escapes intact.
    var decoded = new StringBuilder();
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c == '\\') {
        if (++i == value.length()) throw invalid();
        c = value.charAt(i);
        if (c == 'n' || c == 'N') c = '\n';
        else if (c != ',' && c != ';' && c != '\\') throw invalid();
      }
      decoded.append(c);
    }
    boolean quoted = false;
    for (int i = 0; i < decoded.length(); i++) {
      char c = decoded.charAt(i);
      if (quoted && c == '\\') ++i;
      else if (c == '"') quoted = !quoted;
      else if (!quoted && (c == ' ' || c == '\n' || c == '\r' || c == '\t')) throw invalid();
    }
    if (decoded.isEmpty()) throw invalid();
    try {
      JSON.readTree(decoded.toString());
    } catch (JacksonException malformed) {
      throw invalid();
    }
  }

  static List<String> split(String text, char delimiter) {
    var parts = new ArrayList<String>();
    int start = 0;
    for (int i = 0; i < text.length(); ++i) {
      if (text.charAt(i) == '\\') ++i;
      else if (text.charAt(i) == delimiter) {
        parts.add(text.substring(start, i));
        start = i + 1;
      }
    }
    parts.add(text.substring(start));
    return parts;
  }

  private static int index(String value) {
    if (!value.matches("[0-9]+")) throw invalid();
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException excessive) {
      throw invalid();
    }
  }

  private static void positions(Contact.Field field, String metadata) {
    var components = split(field.value(), ';');
    boolean name = field.name().equals("N");
    if (components.size() > (name ? 7 : 18)) throw invalid();
    var fields = components.stream().map(part -> split(part, ',')).toList();
    boolean extended = !name && fields.stream().skip(7).flatMap(List::stream).anyMatch(s -> !s.isEmpty());
    Set<String> surnames = name && fields.size() > 5 ? new HashSet<>(fields.get(5)) : Set.of();
    Set<String> generations = name && fields.size() > 6 ? new HashSet<>(fields.get(6)) : Set.of();
    int count = 0;
    for (int i = 0; i < fields.size(); i++) {
      if (extended && i == 2) continue;
      for (String part : fields.get(i)) {
        if (part.isEmpty() || i == 0 && surnames.contains(part) || i == 4 && generations.contains(part))
          continue;
        ++count;
      }
    }

    var entries = split(metadata, ';');
    if (entries.size() < 2) throw invalid();
    for (int i = 0; i < entries.size(); ++i) {
      String entry = entries.get(i);
      if (i == 0 && entry.isEmpty()) continue;
      if (entry.startsWith("s,")) {
        if (split(entry.substring(2), ',').size() != 1) throw invalid();
        continue;
      }
      if (i == 0) throw invalid();
      int comma = entry.indexOf(',');
      int component = index(comma < 0 ? entry : entry.substring(0, comma));
      int value = comma < 0 ? 0 : index(entry.substring(comma + 1));
      if (comma >= 0 && value == 0 || component >= fields.size()
          || value >= fields.get(component).size() || fields.get(component).get(value).isEmpty())
        throw invalid();
      --count;
    }
    if (count != 0) throw invalid();
  }
}
