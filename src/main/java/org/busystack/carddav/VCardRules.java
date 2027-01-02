package org.busystack.carddav;

import static org.busystack.carddav.Contact.*;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.busystack.dav.protocol.DavException;
import org.springframework.http.MediaType;

/** Admission checks are separate from extraction of already stored field values. */
final class VCardRules {
  private VCardRules() {}

  static void admit(Contact card, String media) {
    if (media != null) {
      try {
        var type = MediaType.parseMediaType(media);
        String requested = type.getParameter("version");
        if (!type.getType().equalsIgnoreCase("text") || !type.getSubtype().equalsIgnoreCase("vcard")
            || type.getCharset() != null && !type.getCharset().equals(StandardCharsets.UTF_8)
            || requested != null && !unquote(requested).equals(card.version())) throw unsupported();
      } catch (IllegalArgumentException invalidMediaType) {
        throw unsupported();
      }
    }
    boolean v4 = "4.0".equals(card.version());
    var unique = Set.of("KIND", "N", "BDAY", "ANNIVERSARY", "GENDER", "PRODID", "REV", "CREATED", "LANGUAGE", "BIRTHPLACE", "DEATHPLACE", "DEATHDATE");
    Map<String,String> alternatives = new HashMap<>();
    Set<String> sources = new HashSet<>();
    Set<String> references = new HashSet<>();
    boolean group = false, members = false;
    for (Field field : card.fields()) {
      var params = parameters(field.raw(), v4, true);
      VCardValues.validate(field,params,v4);
      if (!v4) continue;
      for (String pref : params.getOrDefault("PREF", List.of())) {
        if (!pref.matches("[0-9]{1,2}|100") || Integer.parseInt(pref) == 0) throw invalid();
      }
      if (params.getOrDefault("SORT-AS", List.of()).size() > components(field.value())) throw invalid();
      if (params.containsKey("PID")) {
        if (unique.contains(field.name()) || Set.of("UID", "VERSION", "CLIENTPIDMAP").contains(field.name()))
          throw invalid();
        for (String pid : params.get("PID")) {
          int dot = pid.indexOf('.');
          positive(dot < 0 ? pid : pid.substring(0, dot));
          if (dot >= 0) references.add(positive(pid.substring(dot + 1)));
        }
      }
      if (field.name().equals("CLIENTPIDMAP")) {
        int split = field.value().indexOf(';');
        if (split < 1) throw invalid();
        if (!sources.add(positive(field.value().substring(0, split)))) throw invalid();
        try {
          if (!java.net.URI.create(field.value().substring(split + 1)).isAbsolute()) throw invalid();
        } catch (IllegalArgumentException malformed) {
          throw invalid();
        }
      }
      ConversionMetadata.validate(field, params);
      if (unique.contains(field.name())) {
        var ids = params.getOrDefault("ALTID", List.of());
        if (ids.size() > 1) throw invalid();
        String id = ids.isEmpty() ? "" : ids.getFirst();
        String prior = alternatives.putIfAbsent(field.name(), id);
        // RFC 6350 §5.4 counts alternative representations as one instance.
        if (prior != null && (id.isEmpty() || !prior.equals(id))) throw invalid();
      }
      switch (field.name()) {
        case "KIND" -> group = "group".equalsIgnoreCase(field.value());
        case "MEMBER" -> members = true;
        case "N", "ADR" -> {
          int count = components(field.value());
          boolean name = field.name().equals("N");
          if (count < (name ? 5 : 7) || count > (name ? 7 : 18)) throw invalid();
        }
      }
    }
    if (members && !group || !sources.containsAll(references)) throw invalid();
  }

  // RFC 6350 §§5.5 and 6.7.7 use integers. Compare without a machine word limit.
  private static String positive(String value) {
    int start = 0;
    while (start < value.length() && value.charAt(start) == '0') start++;
    if (start == value.length() || !value.matches("[0-9]+")) throw invalid();
    return value.substring(start);
  }

  private static DavException unsupported() {
    return new DavException(403, card("supported-address-data"));
  }

  static int components(String value) {
    int count = 1;
    for (int i = 0; i < value.length(); ++i) {
      if (value.charAt(i) == '\\') ++i;
      else if (value.charAt(i) == ';') ++count;
    }
    return count;
  }

  static DavException conversion() {
    return new DavException(415, card("supported-address-data-conversion"));
  }

  private static String unquote(String value) {
    if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\""))
      return value.substring(1,value.length()-1);
    if (value.contains("\"")) throw new IllegalArgumentException();
    return value;
  }

  /** Delimiters inside quoted parameter values are data. Only v4 uses RFC 6868 escaping. */
  static Map<String,List<String>> parameters(String raw, boolean v4) {
    return parameters(raw, v4, false);
  }

  private static Map<String,List<String>> parameters(String raw, boolean v4, boolean admission) {
    int first = raw.indexOf(';');
    if (first == -1) return Map.of();
    Map<String,List<String>> result = new HashMap<>();
    int start = first + 1;
    boolean quoted = false;
    String name = null;
    for (int i = start; i <= raw.length(); ++i) {
      char c = i == raw.length() ? ';' : raw.charAt(i);
      if (c == '"') quoted = !quoted;
      if (quoted) continue;
      if (name == null && c == '=') {
        name = raw.substring(start,i).toUpperCase(Locale.ROOT);
        if (!name.matches("[A-Z0-9-]+")) throw invalid();
        start = i + 1;
      } else if (c == ',' || c == ';') {
        if (name == null) throw invalid();
        String value;
        try {
          value = unquote(raw.substring(start,i));
        } catch (IllegalArgumentException badQuote) {
          throw invalid();
        }
        if (value.contains("\"")) throw invalid();
        if (admission && (name.equals("JSPTR") || name.equals("JSCOMPS"))
            && (i == start || raw.charAt(start) != '"')) throw invalid();
        var values = result.computeIfAbsent(name, ignored -> new ArrayList<>());
        String decoded = !v4 ? value : value.replace("^^","\0").replace("^'","\"").replace("^n","\n").replace('\0','^');
        if (name.equals("TYPE")) values.addAll(Arrays.asList(decoded.split(",",-1)));
        else values.add(decoded);
        if (c == ';') name = null;
        start = i + 1;
      }
    }
    if (quoted) throw invalid();
    return result;
  }
}
