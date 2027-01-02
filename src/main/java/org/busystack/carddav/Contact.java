package org.busystack.carddav;

import ezvcard.Ezvcard;
import ezvcard.VCardVersion;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.xml.namespace.QName;
import org.busystack.dav.protocol.DavException;

record Contact(String uid, String version, List<Field> fields,
               String opening, String closing, boolean validLineBreaks) {
  boolean groupedEnvelope() {
    return opening.contains(".") || closing.contains(".");
  }

  // RFC 2426 §4 and RFC 6350 §§3.2–3.3 require CRLF, including after END.
  // Older stored representations may lack the terminator or use LF only.
  private static boolean wireBreaks(String text, boolean v4) {
    if (!text.endsWith("\r\n")) return false;
    for (int i=0;i<text.length();i++) {
      char c=text.charAt(i);
      if (c=='\n') return false;
      if (c!='\r') continue;
      if (text.charAt(++i)!='\n') return false;
      if (v4 && (text.startsWith(" \r\n",i+1)||text.startsWith("\t\r\n",i+1))) return false;
    }
    return true;
  }

  static final String NS = "urn:ietf:params:xml:ns:carddav";
  record Field(String name, String raw, String value) {
    boolean matches(String selector) {
      return matchesName(selector, raw.split(";", 2)[0]);
    }
  }

  // RFC 6352 §§10.4.2, 10.5.1. A bare name includes every group.
  static boolean validName(String key) {
    return key.matches("(?:[a-zA-Z0-9-]+\\.)?[a-zA-Z0-9-]+");
  }

  static boolean matchesName(String selector, String key) {
    return selector.equalsIgnoreCase(selector.indexOf('.') < 0
        ? key.substring(key.lastIndexOf('.') + 1) : key);
  }

  static QName card(String local) { return new QName(NS, local); }
  static DavException invalid() { return new DavException(403, card("valid-address-data")); }

  static Contact parse(byte[] content) {
    return parse(content,false);
  }

  // An inline v3 AGENT is not itself an address object resource. Its UID is optional.
  static Contact parse(byte[] content,boolean embedded) {
    if (content.length > 1048576) throw new DavException(403, card("max-resource-size"));
    try {
      var text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString();
      if (text.indexOf('\0') >= 0) throw invalid();
      String[] lines = text.replaceAll("\\r?\\n[ \\t]", "").split("\\r?\\n", -1);
      int end = lines.length - 1;
      while (end>=0 && lines[end].isEmpty()) end--;
      if (end < 4 || !lines[0].matches("(?i)(?:[a-z0-9-]+\\.)?BEGIN:VCARD")
          || !lines[end].matches("(?i)(?:[a-z0-9-]+\\.)?END:VCARD")) throw invalid();
      int first=1;
      while (first<end && lines[first].isEmpty()) first++;
      var fields = new ArrayList<Field>();
      for (int i=first; i<end; i++) {
        String line = lines[i];
        int colon = delimiter(line, ':');
        if (colon < 1 || line.codePoints().anyMatch(cp -> cp < 32 && cp != '\t' || cp == 127))
          throw invalid();
        String raw = line.substring(0,colon);
        String key = raw.split(";",2)[0];
        String name = key.substring(key.lastIndexOf('.')+1).toUpperCase(Locale.ROOT);
        if (name.equals("BEGIN") || name.equals("END") || !validName(key)) throw invalid();
        fields.add(new Field(name, raw, line.substring(colon+1)));
        if (fields.size()>4096) throw new DavException(403, card("max-resource-size"));
      }
      var versions = fields.stream().filter(f -> f.name().equals("VERSION")).toList();
      long identifiers=fields.stream().filter(f -> f.name().equals("UID")).count();
      if (versions.size()!=1 || identifiers>1 || !embedded && identifiers==0) throw invalid();
      String version = versions.getFirst().value();
      if (!List.of("3.0","4.0").contains(version))
        throw new DavException(403, card("supported-address-data"));
      boolean v4=version.equals("4.0");
      if (v4 && (first!=1 || lines.length>end+2 || lines[0].contains(".")
          || lines[end].contains(".") || !fields.getFirst().name().equals("VERSION"))) throw invalid();
      // Use the library only for the mandatory model. Inline XML and AGENT
      // must go through our bounded parsers before any content-specific decoding.
      var core=new StringBuilder("BEGIN:VCARD\r\nVERSION:").append(version).append("\r\n");
      for (var field:fields)
        if (field.name().equals("UID") || field.name().equals("FN") || field.name().equals("N"))
          core.append(field.raw()).append(':').append(field.value()).append("\r\n");
      var parsed = Ezvcard.parse(core.append("END:VCARD\r\n").toString()).all();
      if (parsed.size()!=1) throw invalid();
      var model = parsed.getFirst();
      if (model.getVersion() != (version.equals("4.0") ? VCardVersion.V4_0 : VCardVersion.V3_0)
          || model.getFormattedName()==null || identifiers!=0 && model.getUid()==null
          || version.equals("3.0") && model.getStructuredName()==null) throw invalid();
      if (identifiers==0) return new Contact(null,version,List.copyOf(fields),
          lines[0],lines[end],wireBreaks(text,v4));
      var uid=model.getUid().getValue();
      if (uid==null || uid.isBlank() || uid.getBytes(StandardCharsets.UTF_8).length>1024) throw invalid();
      return new Contact(uid,version,List.copyOf(fields),lines[0],lines[end],wireBreaks(text,v4));
    } catch (CharacterCodingException | IllegalArgumentException ex) {
      throw invalid();
    }
  }

  static int delimiter(String s, char delimiter) {
    boolean quoted=false;
    for (int i=0;i<s.length();i++) {
      if (s.charAt(i)=='"') quoted=!quoted;
      if (!quoted && s.charAt(i)==delimiter) return i;
    }
    return -1;
  }

  // RFC 5051 §2 applies simple titlecase then compatibility decomposition per codepoint.
  static String collate(String input, String collation) {
    // RFC 4790 §3.1 identifiers are US-ASCII. Unicode case folding would
    // otherwise let a dotless i stand in for a registered initial letter.
    if (!collation.chars().allMatch(c -> c<128)) throw new DavException(403,card("supported-collation"));
    var result = new StringBuilder();
    if ("i;ascii-casemap".equalsIgnoreCase(collation)) {
      input.codePoints().forEach(cp -> result.appendCodePoint(cp>='a' && cp<='z'?cp-32:cp));
    } else if ("default".equalsIgnoreCase(collation)
        || "i;unicode-casemap".equalsIgnoreCase(collation)) {
      input.codePoints().forEach(cp -> result.append(Normalizer.normalize(
          Character.toString(Character.toTitleCase(cp)), Normalizer.Form.NFKD)));
    } else throw new DavException(403,card("supported-collation"));
    return result.toString();
  }
}
