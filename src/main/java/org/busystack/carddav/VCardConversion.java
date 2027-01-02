package org.busystack.carddav;

import static org.busystack.carddav.VCardRules.conversion;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.busystack.dav.protocol.DavException;

/**
 * RFC 6352 §5.1.1. Map every occurrence before projection, including parameters and
 * groups. A successful ez-vcard round trip alone can discard unsupported properties.
 */
final class VCardConversion {
  private VCardConversion() {}

  private static final Set<String> COMMON = Set.of(
      "FN","N","NICKNAME","ADR","TEL","EMAIL","TITLE","ROLE","ORG","CATEGORIES",
      "NOTE","PRODID","URL","SOURCE","PHOTO","LOGO","SOUND","KEY","BDAY","REV","UID",
      "IMPP","FBURL","CALADRURI","CALURI","GEO","TZ");
  private static final Set<String> MEDIA = Set.of("PHOTO","LOGO","SOUND");

  static byte[] convert(byte[] content, String version) {
    try {
      Contact source = Contact.parse(content);
      if (source.version().equals(version)) return content;
      VCardRules.stored(source);
      boolean v4 = version.equals("4.0");
      if (v4 && source.groupedEnvelope()) throw conversion();
      var labels=addressLabels(source,v4);
      List<String> lines = new ArrayList<>();
      lines.add("BEGIN:VCARD");
      lines.add("VERSION:" + version);
      for (var field : source.fields()) {
        if (field.name().equals("VERSION")) {
          if (!field.raw().equalsIgnoreCase("VERSION")) throw conversion();
        } else if (!field.name().equals("LABEL") || !v4) {
          String line=map(field,v4);
          if (field.name().equals("ADR") && labels.containsKey(group(field))) {
            String label=labels.get(group(field));
            if (v4) line=withLabel(line,label);
            else lines.add(labelProperty(field,line,label));
          }
          lines.add(line);
        }
      }
      if (!v4 && source.fields().stream().noneMatch(field -> field.name().equals("N")))
        lines.add("N:;;;;");
      lines.add("END:VCARD");
      byte[] rendered = fold(lines);
      var target = Contact.parse(rendered);
      VCardRules.admit(target, null);
      if (!target.version().equals(version) || !target.uid().equals(source.uid())
          || target.fields().size() != lines.size()-2) throw conversion();
      return rendered;
    } catch (IllegalArgumentException | DavException unrepresentable) {
      throw conversion();
    }
  }

  private static String group(Contact.Field field) {
    var key=field.raw().split(";",2)[0];
    return key.substring(0,key.lastIndexOf('.')+1);
  }

  // RFC 2426 §3.2.2 and RFC 6350 §6.3.1. A standalone formatted label
  // needs one unambiguous ADR in the same group, with identical language
  // and delivery types. Refuse to infer an association by property order.
  private static Map<String,String> addressLabels(Contact source,boolean to4) {
    var labels=new HashMap<String,String>();
    var addresses=new HashMap<String,Contact.Field>();
    var ambiguous=new HashSet<String>();
    for (var field:source.fields()) if (field.name().equals("ADR")) {
      var key=group(field);
      if (addresses.put(key,field)!=null) ambiguous.add(key);
      if (!to4) {
        var value=VCardRules.parameters(field.raw(),true).get("LABEL");
        if (value!=null) labels.put(key,value.getFirst());
      }
    }
    if (to4) for (var field:source.fields()) if (field.name().equals("LABEL")) {
      var key=group(field);
      var address=addresses.get(key);
      if (address==null || labels.containsKey(key)) throw conversion();
      var from=VCardRules.parameters(field.raw(),false);
      var to=VCardRules.parameters(address.raw(),false);
      if (!Set.of("TYPE","LANGUAGE","VALUE").containsAll(from.keySet())) throw conversion();
      for (String param:List.of("TYPE","LANGUAGE"))
        if (!Objects.equals(from.get(param),to.get(param))) throw conversion();
      labels.put(key,VCardValues.search(field,false).getFirst());
    }
    if (!Collections.disjoint(ambiguous,labels.keySet())) throw conversion();
    return labels;
  }

  private static String withLabel(String line,String label) {
    if (label.contains("\\n") || label.contains("\\N")) throw conversion();
    String quoted=label.replace("^","^^").replace("\"","^'").replace("\n","\\n");
    int colon=Contact.delimiter(line,':');
    return line.substring(0,colon)+";LABEL=\""+quoted+"\""+line.substring(colon);
  }

  private static String labelProperty(Contact.Field field,String line,String label) {
    var head=new StringBuilder(group(field)).append("LABEL");
    var target=VCardRules.parameters(line.substring(0,Contact.delimiter(line,':')),false);
    for (String param:List.of("LANGUAGE","TYPE"))
      if (target.containsKey(param)) append(head,param,target.get(param),false);
    return head+":"+label.replace("\\","\\\\").replace("\n","\\n")
        .replace(";","\\;").replace(",","\\,");
  }

  private static String map(Contact.Field field, boolean to4) {
    var name = field.name();
    var value = field.value();
    var params = VCardRules.parameters(field.raw(),!to4);
    if (!COMMON.contains(name) && !name.startsWith("X-")) throw conversion();
    // No v3 representation for extended components, ALTID, PID references, JSContact
    // metadata or arbitrary preference ranks. Never strip these and return a partial card.
    if (!to4 && (name.equals("N") && VCardRules.components(value)>5
        || name.equals("ADR") && VCardRules.components(value)>7)) throw conversion();

    StringBuilder head = new StringBuilder(field.raw().split(";",2)[0]);
    var types = new ArrayList<String>();
    boolean inline=to4 && MEDIA.contains(name) && params.containsKey("ENCODING");
    String media=null;
    for (var entry : params.entrySet()) {
      String key = entry.getKey();
      List<String> values = entry.getValue();
      switch (key) {
        case "VALUE" -> { /* Mapped below with its value. */ }
        case "TYPE" -> {
          for (String type : values) {
            if (to4 && type.equalsIgnoreCase("pref")) head.append(";PREF=1");
            else if (to4 && name.equals("ADR")
                && Set.of("dom","intl","postal","parcel").contains(type.toLowerCase(Locale.ROOT))) throw conversion();
            else if (MEDIA.contains(name)) {
              if (!to4 || media!=null) throw conversion();
              media=(name.equals("SOUND")?"audio/":"image/")+type.toLowerCase(Locale.ROOT);
            }
            else types.add(type);
          }
        }
        case "PREF" -> {
          if (to4 || !Set.of("1","01").contains(values.getFirst())
              || !Set.of("ADR","TEL","EMAIL","IMPP","FBURL","CALADRURI","CALURI").contains(name)) throw conversion();
          // Add PREF last, as required by the v3 EMAIL grammar.
        }
        case "ENCODING" -> {
          if (!inline) throw conversion();
        }
        case "MEDIATYPE" -> {
          String prefix=name.equals("SOUND")?"audio/":"image/";
          if (to4 || !MEDIA.contains(name) || !values.getFirst().toLowerCase(Locale.ROOT).startsWith(prefix)
              || !values.getFirst().substring(prefix.length()).matches("[a-zA-Z0-9-]+")) throw conversion();
          types.add(values.getFirst().substring(prefix.length()));
        }
        case "LABEL" -> {
          if (to4 || !name.equals("ADR")) throw conversion(); // Rendered as a separate property.
        }
        case "LANGUAGE" -> append(head,key,values,to4);
        default -> {
          if (!key.startsWith("X-")) throw conversion();
          append(head,key,values,to4);
        }
      }
    }
    if (!to4 && name.equals("EMAIL") && types.size()>1) throw conversion();
    if (!to4 && params.containsKey("PREF")) {
      if (name.equals("EMAIL") && types.isEmpty()) types.add("internet");
      types.add("PREF");
    }
    if (!types.isEmpty()) append(head,"TYPE",types,to4);
    String type = params.getOrDefault("VALUE",List.of("")).getFirst().toLowerCase(Locale.ROOT);
    if (to4 && type.equals("ptext")) type="text";
    if (to4 && (name.equals("N") || name.equals("ADR")))
      value += ";".repeat((name.equals("N") ? 5 : 7) - VCardRules.components(value));
    if (name.equals("UID")) {
      if (to4) head.append(";VALUE=text");
      else if (!type.equals("text")) value = value.replace("\\,",",").replace(",", "\\,").replace(";", "\\;");
    } else if (name.equals("BDAY") || name.equals("REV")) {
      if (to4) {
        value=basicDate(value);
      } else {
        if (type.equals("text") || !value.matches("[0-9]{8}(T[0-9]{6}(Z|[+-][0-9]{4})?)?"))
          throw conversion();
        if (name.equals("BDAY") && value.contains("T")) head.append(";VALUE=date-time");
      }
    } else if (name.equals("TZ")) {
      if (to4 && !type.equals("text")) {
        head.append(";VALUE=utc-offset");
        value=value.replace(":","");
      } else if (!to4) {
        if (type.equals("uri")) throw conversion();
        if (type.equals("utc-offset")) value=value.substring(0,3)+":"+(value.length()==3?"00":value.substring(3));
        else {
          head.append(";VALUE=text");
          if (type.isEmpty()) value=escapeSemicolons(value);
        }
      }
    } else if (name.equals("GEO")) {
      value=coordinates(value,to4);
    } else if (MEDIA.contains(name)) {
      if (inline) {
        if (media==null || !matchesMedia(media,Base64.getDecoder().decode(value))) throw conversion();
        value="data:"+media+";base64,"+value;
      } else if (to4) {
        if (!type.equals("uri")) throw conversion();
        if (media!=null) head.append(";MEDIATYPE=").append(media);
      } else head.append(";VALUE=uri");
    } else if (name.equals("KEY")) {
      // KEY defaults to binary in 3.0 and URI in 4.0. Only explicit text maps directly.
      if (!type.equals("text")) throw conversion();
      head.append(";VALUE=text");
    } else if (name.equals("TEL") && !to4 && type.equals("uri")) {
      if (!value.matches("(?i)tel:[+0-9().-]+")) throw conversion();
      value = value.substring(4);
    } else if (!type.isEmpty()) {
      if (name.startsWith("X-")) {
        append(head,"VALUE",params.get("VALUE"),to4);
        if (to4 && (type.equals("date") || type.equals("date-time"))) value=basicDate(value);
        else if (to4 && type.equals("time")) {
          if (value.contains(",")) throw conversion();
          value=value.replace(":","").replace('z','Z');
        }
        else if (type.equals("utc-offset"))
          value=to4 ? value.replace(":","") : value.substring(0,3)+":"+(value.length()==3?"00":value.substring(3));
      }
      else if (!type.equals("text") && !type.equals("uri") && !type.equals("phone-number"))
        throw conversion();
    }
    if (!name.equals("UID") && !name.equals("GEO") && (type.equals("uri") || MEDIA.contains(name)
        || Set.of("URL","SOURCE","IMPP","FBURL","CALADRURI","CALURI").contains(name))) {
      value = to4 ? value.replace(",", "\\,") : value.replace("\\,", ",");
    }
    if (!to4 && !Set.of("N","ADR","ORG").contains(name)
        && (type.equals("text") || type.isEmpty() && Set.of("FN","NICKNAME","EMAIL","TITLE",
            "ROLE","CATEGORIES","NOTE","PRODID","TEL").contains(name)))
      value = escapeSemicolons(value);
    return head + ":" + value;
  }

  // RFC 2425 §5.8.4 uses case-insensitive T/Z and permits extended punctuation.
  // Preserve the sign of the zone. Fractions have no RFC 6350 equivalent.
  private static String basicDate(String value) {
    if (value.contains(",")) throw conversion();
    value=value.replace('t','T').replace('z','Z');
    int split=value.indexOf('T');
    if (split<0) return value.replace("-","");
    return value.substring(0,split).replace("-","")+value.substring(split).replace(":","");
  }

  // RFC 2426 §2.3 requires even unstructured text to escape semicolons. Preserve
  // existing escape pairs, including a literal backslash immediately before a delimiter.
  private static String escapeSemicolons(String value) {
    var result = new StringBuilder();
    for (int i=0; i<value.length(); i++) {
      char c = value.charAt(i);
      if (c==';') result.append('\\');
      result.append(c);
      if (c=='\\' && i+1<value.length()) result.append(value.charAt(++i));
    }
    return result.toString();
  }

  // RFC 5870 §3.3. Latitude and longitude alone have a v3 equivalent. An
  // altitude, uncertainty parameter, CRS, etc. cannot be discarded.
  private static String coordinates(String input,boolean to4) {
    if (!to4 && !input.regionMatches(true,0,"geo:",0,4)) throw conversion();
    // RFC 5870 §3.4.4 equates explicit WGS-84 to the default coordinate
    // system. Extra parameters and non-default systems have no v3 mapping.
    if (!to4) input=input.replaceFirst("(?i);crs=wgs84$","");
    String[] values=(to4?input:input.substring(4).replace("\\,",",")).split(to4?";":",",-1);
    if (values.length!=2) throw conversion();
    for (int i=0;i<2;i++) {
      String part=values[i];
      if (part.startsWith("+") && to4) part=part.substring(1);
      // Both source and target admission check the exact decimal bounds.
      if (!part.matches("-?[0-9]+(\\.[0-9]+)?")) throw conversion();
      if (to4) {
        // The v3 float grammar permits padding beyond geo's two or three
        // integer digits. Preserve every significant digit and the sign.
        int start=part.startsWith("-")?1:0;
        int point=part.indexOf('.');
        if ((point<0?part.length():point)-start>i+2) {
          int first=start;
          while (first+1<part.length() && part.charAt(first)=='0' && part.charAt(first+1)!='.') first++;
          part=part.substring(0,start)+part.substring(first);
        }
      }
      values[i]=part;
    }
    return to4?"geo:"+values[0]+"\\,"+values[1]:values[0]+";"+values[1];
  }

  // Only synthesize a typed data URI when the supplied encoding and signature
  // agree. Other binary formats have no safe inferred media type.
  private static boolean matchesMedia(String type,byte[] content) {
    var signature=HexFormat.of().formatHex(content,0,Math.min(12,content.length));
    return switch (type) {
      case "image/jpeg" -> signature.startsWith("ffd8ff");
      case "image/png" -> signature.startsWith("89504e470d0a1a0a");
      case "image/gif" -> signature.startsWith("474946383761") || signature.startsWith("474946383961");
      case "audio/wav" -> signature.startsWith("52494646") && signature.endsWith("57415645");
      case "audio/mpeg" -> signature.startsWith("494433");
      default -> false;
    };
  }

  // RFC 6350 §3.2 counts the continuation space and never splits a UTF-8 scalar.
  static byte[] fold(List<String> lines) {
    var wire=new StringBuilder();
    for (String line:lines) {
      int octets=0;
      for (int i=0;i<line.length();) {
        int cp=line.codePointAt(i);
        int size=cp<128?1:cp<2048?2:cp<65536?3:4;
        if (octets+size>75) {
          wire.append("\r\n ");
          octets=1;
        }
        wire.appendCodePoint(cp);
        octets+=size;
        i+=Character.charCount(cp);
      }
      wire.append("\r\n");
    }
    return wire.toString().getBytes(StandardCharsets.UTF_8);
  }

  private static void append(StringBuilder head, String key, List<String> values,boolean to4) {
    head.append(';').append(key).append('=');
    var result = new StringJoiner(",");
    for (String value : values) {
      // Literal carets survive both directions. Embedded quotes or newlines
      // cannot be encoded as RFC 2425 param-value text.
      if (to4) value=value.replace("^","^^");
      if (value.indexOf('"')>=0 || value.indexOf('\n')>=0) throw conversion();
      boolean quoted = value.indexOf(':')>=0 || value.indexOf(';')>=0 || value.indexOf(',')>=0;
      result.add(quoted ? "\"" + value + "\"" : value);
    }
    head.append(result);
  }
}
