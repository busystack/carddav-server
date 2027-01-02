package org.busystack.carddav;

import static org.busystack.carddav.Contact.invalid;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;

/** Wire grammar, independent of ez-vcard's fallback to RawProperty on parse warnings. */
final class VCardValues {
  private VCardValues() {}
  private static final Set<String> TEXT = Set.of("FN","N","NICKNAME","ADR","EMAIL","TITLE","ROLE",
      "ORG","CATEGORIES","NOTE","PRODID","VERSION");
  private static final Set<String> TEXT4 = Set.of("KIND","XML","GENDER","PRONOUNS","GRAMGENDER",
      "EXPERTISE","HOBBY","INTEREST","JSPROP");
  private static final Set<String> TEXT3 = Set.of("NAME","PROFILE","LABEL","MAILER","SORT-STRING","CLASS");
  private static final Set<String> URI = Set.of("URL","SOURCE","IMPP","CALADRURI","CALURI","FBURL");
  private static final Set<String> URI4 = Set.of("PHOTO","LOGO","SOUND","GEO","MEMBER",
      "ORG-DIRECTORY","CONTACT-URI");
  private static final Set<String> STRUCTURED = Set.of("N","ADR","ORG","GENDER");
  private static final Set<String> LIST = Set.of("N","ADR","NICKNAME","CATEGORIES");

  // RFC 6350 §§5.6, 6.4.1 and 6.6.6. Other specifications may add typed properties.
  private static final Set<String> NO_TYPE = Set.of("BEGIN","END","SOURCE","KIND","XML","N",
      "BDAY","ANNIVERSARY","GENDER","MEMBER","PRODID","REV","UID","CLIENTPIDMAP","VERSION",
      "BIRTHPLACE","DEATHPLACE","DEATHDATE","CONTACT-URI","CREATED","GRAMGENDER","LANGUAGE","SOCIALPROFILE");
  private static final Set<String> TEL_TYPES = Set.of("text","voice","fax","cell","video","pager","textphone","main-number");
  private static final Set<String> RELATED_TYPES = Set.of("contact","acquaintance","friend","met",
      "co-worker","colleague","co-resident","neighbor","child","parent","sibling","spouse","kin",
      "muse","crush","date","sweetheart","me","agent","emergency");

  // The first type in each row is the default. Unregistered extensions remain opaque
  // unless the sender identifies the value type.
  private static List<String> types(String name, boolean v4) {
    if (TEXT.contains(name) || (v4 ? TEXT4 : TEXT3).contains(name)) return List.of("text");
    if (URI.contains(name) || !v4 && name.equals("CAPURI") || v4 && URI4.contains(name)) return List.of("uri");
    if (v4) return switch (name) {
      case "BDAY","ANNIVERSARY","DEATHDATE" -> List.of("date-and-or-time","text");
      case "REV","CREATED" -> List.of("timestamp");
      case "UID","KEY","RELATED","SOCIALPROFILE" -> List.of("uri","text");
      case "BIRTHPLACE","DEATHPLACE","TEL" -> List.of("text","uri");
      case "LANG","LANGUAGE" -> List.of("language-tag");
      case "TZ" -> List.of("text","utc-offset","uri");
      default -> List.of();
    };
    return switch (name) {
      case "UID" -> List.of("text");
      case "BDAY" -> List.of("date","date-time");
      case "REV" -> List.of("date-time","date");
      case "PHOTO","LOGO","SOUND" -> List.of("binary","uri");
      case "KEY" -> List.of("binary","text");
      case "TEL" -> List.of("phone-number","text");
      case "TZ" -> List.of("utc-offset","text");
      case "AGENT" -> List.of("vcard","uri","text");
      default -> List.of();
    };
  }

  static void validate(Contact.Field field, Map<String,List<String>> params, boolean v4) {
    var name = field.name();
    String raw = field.value();
    var allowed = types(name,v4);
    var kind = valueType(params,allowed,v4);
    if (!v4 && !params.containsKey("VALUE") && (name.equals("REV") || name.equals("BDAY")))
      kind = raw.contains("T") || raw.contains("t") ? "date-time" : "date";
    VCardParameters.validate(name,kind,params,v4,!allowed.isEmpty() || name.equals("CLIENTPIDMAP") || name.equals("GEO"));
    if (!allowed.isEmpty() && !allowed.contains(kind)) throw invalid();
    if (params.containsKey("VALUE") && !kind.matches("[a-zA-Z0-9-]+")) throw invalid();
    // RFC 2426 §§2.4.1, 3.7.2, 5. Charset belongs on the MIME envelope.
    // An explicit value type must agree with the inline binary encoding.
    if (name.equals("GEO") && !v4 && params.containsKey("VALUE")) throw invalid();
    if (params.containsKey("CHARSET")) throw invalid();
    if (params.containsKey("ENCODING") && (v4 || !kind.equals("binary")
        || !"b".equalsIgnoreCase(params.get("ENCODING").getFirst()))) throw invalid();
    if (params.containsKey("CALSCALE") && (!kind.equals("date-and-or-time") || raw.startsWith("T")))
      throw invalid();
    if (params.containsKey("LANGUAGE")) {
      if (kind.equals("date-and-or-time")) throw invalid();
      language(params.get("LANGUAGE").getFirst());
    }
    for (String token : params.getOrDefault("TYPE",List.of())) {
      if (!token.matches("[A-Za-z0-9-]+")) throw invalid();
      var type = token.toLowerCase(Locale.ROOT);
      if (v4 && (NO_TYPE.contains(name) || type.equals("pref")
          || TEL_TYPES.contains(type) && !name.equals("TEL")
          || RELATED_TYPES.contains(type) && !name.equals("RELATED")
          || (type.equals("billing") || type.equals("delivery")) && !name.equals("ADR"))) throw invalid();
    }

    if (!v4) {
      // RFC 2426 §4 permits one email type followed by an optional PREF.
      var emailTypes=params.getOrDefault("TYPE",List.of());
      if (name.equals("EMAIL") && (emailTypes.size()>2 || emailTypes.size()==2
          && (!"pref".equalsIgnoreCase(emailTypes.get(1)) || "pref".equalsIgnoreCase(emailTypes.getFirst()))))
        throw invalid();
      if (name.equals("N") && VCardRules.components(raw)>5
          || name.equals("ADR") && VCardRules.components(raw)>7) throw invalid();
      if (name.equals("GEO")) {
        String[] pair=raw.split(";",3);
        if (pair.length!=2 || !angle(pair[0],90) || !angle(pair[1],180)) throw invalid();
      }
      if (name.equals("SOURCE") && params.containsKey("CONTEXT")) {
        String context=params.get("CONTEXT").getFirst().toLowerCase(Locale.ROOT);
        String prefix=raw.split(":",2)[0].toLowerCase(Locale.ROOT);
        // RFC 2425 §6.1. Protocol contexts also cover their secured schemes.
        // No semantics can be inferred for a private extension context.
        if (!context.startsWith("x-") && !context.equals(prefix)
            && !(context.equals("ldap") && prefix.equals("ldaps"))
            && !(context.equals("http") && prefix.equals("https"))) throw invalid();
      }
      if (name.equals("PROFILE") && !raw.equalsIgnoreCase("VCARD")) throw invalid();
      if (name.equals("CLASS") && !raw.matches("[A-Za-z0-9-]+")) throw invalid();
    } else {
      if ((name.equals("KIND")||name.equals("GRAMGENDER")) && !raw.matches("[A-Za-z0-9-]+")) throw invalid();
      if (name.equals("GENDER") && (!raw.split(";",2)[0].matches("(?i)[MFONU]?")
          || VCardRules.components(raw)>2)) throw invalid();
    }

    // RFC 2426 §2.3 and RFC 6350 §5.2 narrow the generic value-list grammar
    // to N, NICKNAME, ADR and CATEGORIES. Parse a declared scalar once.
    switch (kind) {
      case "uri" -> {
        if (!absoluteUri(raw,v4)) throw invalid();
      }
      case "time" -> {
        if (!(v4?TIME:OLD_TIME).matcher(raw).matches()) throw invalid();
      }
      case "boolean" -> {
        if (!raw.equalsIgnoreCase("true") && !raw.equalsIgnoreCase("false")) throw invalid();
      }
      case "integer" -> {
        if (!raw.matches("[+-]?[0-9]+")) throw invalid();
        // RFC 2425 §5.8.4 has no machine-word limit. RFC 6350 §4.5 has one.
        if (!v4) return;
        try { Long.parseLong(raw); }
        catch (NumberFormatException outOfRange) { throw invalid(); }
      }
      case "float" -> {
        if (!raw.matches("[+-]?[0-9]+(?:\\.[0-9]+)?")) throw invalid();
      }
      case "language-tag" -> language(raw);
      case "timestamp","date-and-or-time","date","date-time" -> date(raw,kind,v4);
      case "utc-offset" -> {
        if (!(v4 ? OFFSET4 : OFFSET3).matcher(raw).matches()) throw invalid();
      }
      case "binary" -> {
        if (!params.containsKey("ENCODING")) throw invalid();
        if (raw.length()%4!=0) throw invalid();
        try { Base64.getDecoder().decode(raw); }
        catch (IllegalArgumentException malformed) { throw invalid(); }
      }
      case "text" -> {
        if (params.containsKey("ENCODING")) throw invalid();
        var text=decoded(field,true,v4);
        if (v4 && name.equals("XML")) {
          try {
            var element=org.busystack.dav.protocol.DavXml.parse(text.getFirst().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (element.getNamespaceURI()==null || element.getNamespaceURI().equals("urn:ietf:params:xml:ns:vcard-4.0"))
              throw invalid();
          } catch (org.busystack.dav.protocol.DavException malformed) { throw invalid(); }
        }
      }
    }
  }

  static boolean absoluteUri(String value,boolean v4) {
    try {
      // RFC 6350 errata 3845 and 3846. Unescape URI commas, never split them.
      String text=v4 ? value.replace("\\,",",") : value;
      if (!text.chars().allMatch(c -> c<128)) return false;
      var uri=java.net.URI.create(text);
      return uri.isAbsolute() && (!uri.getScheme().equalsIgnoreCase("geo") || geo(text.substring(4)));
    } catch (IllegalArgumentException malformed) { return false; }
  }

  // Compare decimal degrees without rounding a fraction just beyond a pole
  // or the date line into a valid value. Leading zeroes do not change a limit.
  private static boolean angle(String raw,int maximum) {
    if (!raw.matches("[+-]?[0-9]+(?:\\.[0-9]+)?")) return false;
    int degrees=0;
    for (int i=raw.charAt(0)=='+'||raw.charAt(0)=='-'?1:0;i<raw.length();i++) {
      if (raw.charAt(i)=='.') return degrees<maximum || raw.substring(i+1).matches("0+");
      degrees=10*degrees+raw.charAt(i)-'0';
      if (degrees>maximum) return false;
    }
    return true;
  }

  // RFC 5870 §§3.3–3.4. Do not interpret a non-WGS84 CRS as latitude and longitude.
  private static boolean geo(String path) {
    String[] parts=path.split(";",-1);
    String[] point=parts[0].split(",",4);
    if (point.length<2 || point.length>3) return false;
    for (String c:point) if (!c.matches("-?[0-9]+(?:\\.[0-9]+)?")) return false;
    int next=1;
    boolean wgs84=true;
    if (next<parts.length && parts[next].regionMatches(true,0,"crs=",0,4)) {
      String crs=parts[next++].substring(4);
      if (!crs.matches("[a-zA-Z0-9-]+")) return false;
      wgs84=crs.equalsIgnoreCase("wgs84");
    }
    if (next<parts.length && parts[next].regionMatches(true,0,"u=",0,2)
        && !parts[next++].substring(2).matches("[0-9]+(?:\\.[0-9]+)?")) return false;
    for (;next<parts.length;next++) {
      var pair=parts[next].split("=",2);
      if (!pair[0].matches("[a-zA-Z0-9-]+") || pair[0].equalsIgnoreCase("u")
          || pair[0].equalsIgnoreCase("crs")) return false;
      // URI.create already checked every percent escape.
      if (pair.length==2 && !pair[1].matches("[a-zA-Z0-9_.!~*'()\\[\\]:&+$%-]+")) return false;
    }
    // RFC 5870 §3.3 narrows the generic coordinate grammar for WGS-84.
    // Leading zeroes count towards the latitude and longitude widths.
    return !wgs84 || point[0].matches("-?[0-9]{1,2}(?:\\.[0-9]+)?")
        && point[1].matches("-?[0-9]{1,3}(?:\\.[0-9]+)?")
        && angle(point[0],90) && angle(point[1],180);
  }

  private static void language(String value) {
    // The JDK recognizes letter extension keys but rejects the digits
    // allowed by RFC 5646 §2.1. Substitute solely for its syntax pass.
    try { new Locale.Builder().setLanguageTag(value.replaceAll("-[0-9](?=-)","-a")); }
    catch (IllformedLocaleException malformed) { throw invalid(); }
    // RFC 5646 §§2.2.5–2.2.6. The Java builder can normalize away a duplicate
    // extension singleton. Only compare variants and singleton keys, never
    // free-form private-use subtags or values inside an extension.
    String[] parts=value.toLowerCase(Locale.ROOT).split("-");
    if (parts[0].equals("x") || parts[0].equals("i")) return;
    // RFC 5646 §2.2.2 reserves second and third extlang slots permanently.
    // The complete grandfathered tag zh-min-nan belongs to its own production.
    if (parts.length>1 && parts[1].matches("[a-z]{3}") && !value.equalsIgnoreCase("zh-min-nan")
        && (parts[0].length()>3 || parts.length>2 && parts[2].matches("[a-z]{3}"))) throw invalid();
    Set<String> seen=new HashSet<>();
    boolean extension=false;
    for (int i=1;i<parts.length;i++) {
      String subtag=parts[i];
      if (subtag.equals("x")) break;
      if (subtag.length()==1) {
        if (!seen.add(subtag)) throw invalid();
        extension=true;
      } else if (!extension && (subtag.length()>=5
          || subtag.length()==4 && Character.isDigit(subtag.charAt(0))) && !seen.add(subtag))
        throw invalid();
    }
  }

  private static String valueType(Map<String,List<String>> params,List<String> allowed,boolean v4) {
    if (params.containsKey("VALUE")) {
      var kind=params.get("VALUE").getFirst().toLowerCase(Locale.ROOT);
      // RFC 2426 §4 text-param. Admission and filtering must agree about
      // which escapes, list delimiters and structured components apply.
      return !v4 && kind.equals("ptext") && allowed.contains("text") ? "text" : kind;
    }
    if (params.containsKey("ENCODING")) return "binary";
    return allowed.isEmpty() ? "" : allowed.getFirst();
  }

  // Query the individual components of compound and list properties. Only TEXT has
  // backslash escapes. In particular commas inside data URIs are not list delimiters.
  static List<String> search(Contact.Field field, boolean v4) {
    var kind = valueType(VCardRules.parameters(field.raw(),v4),types(field.name(),v4),v4);
    return switch (kind) {
      case "text","phone-number","" -> decoded(field,false,v4);
      // Retain the logical search values of previously stored extension lists.
      case "date","time","date-time","date-and-or-time","integer","float" ->
          v4 ? List.of(field.value().split(",",-1)) : List.of(field.value());
      case "uri" -> List.of(v4 ? field.value().replace("\\,",",") : field.value());
      default -> List.of(field.value());
    };
  }

  private static List<String> decoded(Contact.Field field, boolean strict, boolean v4) {
    String input = field.value();
    boolean structured = STRUCTURED.contains(field.name());
    boolean list = LIST.contains(field.name());
    if (!strict && !structured && !list && input.indexOf('\\')<0) return List.of(input);
    var values = new ArrayList<String>();
    var part = new StringBuilder();
    for (int i=0; i<input.length(); i++) {
      char c = input.charAt(i);
      if (c=='\\') {
        if (i+1 == input.length()) {
          if (strict) throw invalid();
        } else {
          c = input.charAt(++i);
          if (c=='n' || c=='N') c='\n';
          else if (c!='\\' && c!=',' && c!=';') {
            if (strict) throw invalid();
            part.append('\\');
          }
        }
      } else if (c==';' && structured || c==',' && list) {
        if (!strict) values.add(part.toString());
        part.setLength(0);
        continue;
      } else if (strict && (c==',' || c==';' && !v4)) throw invalid();
      part.append(c);
    }
    values.add(part.toString());
    return values;
  }

  // RFC 6350 §4.3 vs RFC 2425 §5.8.4. Syntax checks include disallowed
  // truncation/reduction combinations. LocalDate supplies leap year and month lengths.
  private static final String HOUR = "(?:[01][0-9]|2[0-3])";
  private static final String MIN = "[0-5][0-9]";
  private static final String SEC = "(?:[0-5][0-9]|60)";
  private static final Pattern OFFSET4 = Pattern.compile("[+-]"+HOUR+"(?:"+MIN+")?");
  private static final Pattern OFFSET3 = Pattern.compile("[+-]"+HOUR+":"+MIN);
  private static final String ZONE = "(?:Z|"+OFFSET4+")?";
  private static final String CLOCK = HOUR+"(?:"+MIN+"(?:"+SEC+")?)?";
  private static final Pattern TIME = Pattern.compile(CLOCK+ZONE+"|-"+MIN+"(?:"+SEC+")?|--"+SEC);
  private static final Pattern NOTRUNC = Pattern.compile(CLOCK+ZONE);
  private static final Pattern COMPLETE = Pattern.compile(HOUR+MIN+SEC+ZONE);
  private static final Pattern OLD_TIME = Pattern.compile(HOUR+":?"+MIN+":?"+SEC+
      "(?:,[0-9]+)?(?:[Zz]|[+-]"+HOUR+":?"+MIN+")?");

  static void date(String raw, String kind, boolean v4) {
    if (!v4) raw=raw.replace('t','T');
    int split = raw.indexOf('T');
    String date = split<0 ? raw : raw.substring(0,split);
    String time = split<0 ? "" : raw.substring(split+1);
    boolean stamp = kind.equals("timestamp");
    if (!v4) {
      if (!date.matches("[0-9]{8}|[0-9]{4}-[0-9]{2}-[0-9]{2}")) throw invalid();
      date = date.replace("-","");
      if (kind.equals("date-time") ? !OLD_TIME.matcher(time).matches() : split>=0) throw invalid();
    } else if (stamp) {
      if (!COMPLETE.matcher(time).matches()) throw invalid();
    } else if (split==0 && kind.equals("date-and-or-time")) {
      if (!TIME.matcher(time).matches()) throw invalid();
      return;
    } else {
      if (split>=0 && (kind.equals("date") || !NOTRUNC.matcher(time).matches())
          || split<0 && kind.equals("date-time")) throw invalid();
      if (split<0) {
        if (date.matches("[0-9]{4}")) return;
        if (date.matches("[0-9]{4}-[0-9]{2}")) date = date.replace("-","")+"01";
        if (date.matches("--[0-9]{2}")) date += "01";
      }
      if (date.matches("--[0-9]{4}")) date = "2000"+date.substring(2);
      if (date.matches("---[0-9]{2}")) date = "200001"+date.substring(3);
    }
    if (!date.matches("[0-9]{8}")) throw invalid();
    try {
      LocalDate.of(Integer.parseInt(date.substring(0,4)),Integer.parseInt(date.substring(4,6)),
          Integer.parseInt(date.substring(6)));
    } catch (DateTimeException malformed) { throw invalid(); }
  }
}
