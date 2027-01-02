package org.busystack.carddav;

import static org.busystack.carddav.Contact.invalid;
import java.util.*;
import org.springframework.http.MediaType;

/** Parameter applicability is checked against the declared type, before indexing or conversion. */
final class VCardParameters {
  private VCardParameters() {}

  private static final Set<String> SINGLE = Set.of("VALUE","PREF","ALTID","LANGUAGE","CALSCALE","ENCODING",
      "MEDIATYPE","GEO","TZ","LABEL","INDEX","LEVEL","PROP-ID","CC","AUTHOR","AUTHOR-NAME","CREATED",
      "DERIVED","PHONETIC","SCRIPT","SERVICE-TYPE","USERNAME","JSPTR","JSCOMPS","CONTEXT");
  private static final Set<String> NO_ALTERNATIVE = Set.of("KIND","GENDER","PRODID","REV","UID","CLIENTPIDMAP",
      "VERSION","CONTACT-URI","CREATED","GRAMGENDER","LANGUAGE");
  private static final Set<String> V3_TEXT = Set.of("FN","N","NICKNAME","ADR","LABEL","MAILER","TITLE","ROLE",
      "ORG","CATEGORIES","NOTE","SORT-STRING","AGENT","KEY");
  private static final Set<String> V3_TYPED = Set.of("PHOTO","LOGO","SOUND","ADR","LABEL","TEL","EMAIL",
      "UID","KEY","IMPP");
  private static final Set<String> V3_CALENDAR = Set.of("FBURL","CALADRURI","CAPURI","CALURI");
  private static final Set<String> V4_LANGUAGE = Set.of("FN","N","NICKNAME","BDAY","ANNIVERSARY","ADR",
      "TITLE","ROLE","LOGO","ORG","RELATED","NOTE","SOUND","BIRTHPLACE","DEATHPLACE","DEATHDATE",
      "EXPERTISE","HOBBY","INTEREST","ORG-DIRECTORY","GRAMGENDER","PRONOUNS","JSPROP");
  private static final Set<String> SKILLS = Set.of("HOBBY","INTEREST","EXPERTISE");
  private static final Set<String> MESSAGING = Set.of("IMPP","SOCIALPROFILE");

  static void validate(String name, String kind, Map<String,List<String>> params, boolean v4, boolean registered) {
    for (var key : params.keySet()) {
      var values = params.get(key);
      if (SINGLE.contains(key) && values.size()!=1) throw invalid();
      String value = values.getFirst();
      if (key.equals("GROUP") || key.equals("VALUE") && value.equalsIgnoreCase("unknown")) throw invalid();
      if (!v4) {
        // RFC 4770 §3 extends the list of TYPE tokens, not the set of parameters.
        if (name.equals("IMPP") && !key.equals("TYPE")) throw invalid();
        if (registered && switch (key) {
          // RFC 2739 §2.3, verified erratum 7914. Calendar references can
          // designate a default with TYPE=PREF, including v3-only CAPURI.
          case "TYPE" -> V3_CALENDAR.contains(name) ? values.size()!=1 || !value.equalsIgnoreCase("pref")
              : !V3_TYPED.contains(name);
          case "LANGUAGE" -> !V3_TEXT.contains(name);
          case "CONTEXT" -> !name.equals("SOURCE") || !value.matches("[A-Za-z0-9-]+");
          case "VALUE" -> Set.of("NAME","PROFILE","GEO","PRODID","UID","URL","VERSION","CLASS").contains(name);
          case "ENCODING" -> false; // Validated with the inline data.
          default -> SINGLE.contains(key) || key.equals("PID") || key.equals("SORT-AS");
        }) throw invalid();
        continue;
      }
      boolean bad = switch (key) {
        case "LANGUAGE" -> registered && (!V4_LANGUAGE.contains(name) || name.equals("RELATED")&&!kind.equals("text"));
        case "VALUE" -> name.equals("CLIENTPIDMAP");
        case "PREF","INDEX" -> registered && (VCardRules.UNIQUE.contains(name)
            || Set.of("UID","VERSION","CLIENTPIDMAP").contains(name));
        case "ALTID" -> NO_ALTERNATIVE.contains(name);
        case "CALSCALE" -> !value.matches("[A-Za-z0-9-]+");
        case "SORT-AS" -> !Set.of("N","ORG","ADR").contains(name);
        case "MEDIATYPE" -> !kind.equals("uri") || !media(value);
        case "GEO" -> !name.equals("ADR") || !VCardValues.absoluteUri(value,true);
        case "TZ","LABEL" -> !name.equals("ADR");
        case "CC" -> !name.equals("ADR") || !value.matches("[A-Za-z]{2}");
        case "LEVEL" -> !SKILLS.contains(name) || !(name.equals("EXPERTISE")
            ? Set.of("beginner","average","expert") : Set.of("high","medium","low")).contains(value.toLowerCase(Locale.ROOT));
        case "AUTHOR" -> !VCardValues.absoluteUri(value,false);
        case "AUTHOR-NAME" -> value.isEmpty();
        case "DERIVED" -> !value.equalsIgnoreCase("true") && !value.equalsIgnoreCase("false");
        case "PHONETIC" -> !Set.of("N","ADR").contains(name) || !value.matches("[A-Za-z0-9-]+")
            || !params.containsKey("ALTID") || value.equalsIgnoreCase("script") && !params.containsKey("SCRIPT");
        case "PROP-ID" -> !value.matches("[A-Za-z0-9_-]{1,255}");
        case "SCRIPT" -> !value.matches("[A-Za-z]{4}");
        case "SERVICE-TYPE" -> !MESSAGING.contains(name);
        case "USERNAME" -> !MESSAGING.contains(name) || !kind.equals("uri");
        default -> false; // Unknown parameter names are preserved per RFC 6350 §5.
      };
      if (bad) throw invalid();
      if (key.equals("INDEX") && !value.matches("\\+?0*[1-9][0-9]*")) throw invalid();
      if (key.equals("INDEX")) {
        try { Long.parseLong(value); }
        catch (NumberFormatException overflow) { throw invalid(); }
      }
      if (key.equals("CREATED")) VCardValues.date(value,"timestamp",true);
    }
    if (v4 && name.equals("SOCIALPROFILE") && kind.equals("text") && !params.containsKey("SERVICE-TYPE"))
      throw invalid();
  }

  private static boolean media(String value) {
    try {
      var type=MediaType.parseMediaType(value);
      return !type.isWildcardType() && !type.isWildcardSubtype();
    } catch (IllegalArgumentException malformed) { return false; }
  }

  /** RFC 9554 §§3.2, 4.6–4.7, scoped to a single vCard, including grouped fields. */
  static final class Relationships {
    private record Alternative(String name,String id) {}
    private record Phonetic(Alternative key,Set<Integer> positions) {}
    private int contactCount;
    private boolean contactMethod,contactPreference;
    private final Set<String> genders=new HashSet<>();
    private final Set<Alternative> propertyIds=new HashSet<>();
    private final Map<Alternative,List<Set<Integer>>> originals=new HashMap<>();
    private final Map<Alternative,Set<String>> languages=new HashMap<>();
    private final List<Phonetic> phonetics=new ArrayList<>();

    void record(Contact.Field field,Map<String,List<String>> params) {
      var name=field.name();
      if (name.equals("CONTACT-URI")) {
        // RFC 8605 §2.1 permits extra schemes alongside at least one
        // mail or web contact. Compare schemes case-insensitively.
        contactCount++;
        contactPreference |= params.containsKey("PREF");
        String scheme=field.value().split(":",2)[0].toLowerCase(Locale.ROOT);
        contactMethod |= Set.of("mailto","http","https").contains(scheme);
      }
      var language=params.getOrDefault("LANGUAGE",List.of("")).getFirst().toLowerCase(Locale.ROOT);
      if (name.equals("GRAMGENDER") && !genders.add(language)) throw invalid();
      if (params.containsKey("PROP-ID") && !propertyIds.add(new Alternative(name,params.get("PROP-ID").getFirst())))
        throw invalid();
      if (!params.containsKey("ALTID") || !(name.equals("ADR") || name.equals("N"))) return;
      var key=new Alternative(name,params.get("ALTID").getFirst());
      var positions=new HashSet<Integer>();
      var fields=ConversionMetadata.split(field.value(),';');
      for (int i=0;i<fields.size();i++) if (!fields.get(i).isEmpty()) positions.add(i);
      if (params.containsKey("PHONETIC")) {
        if (!languages.computeIfAbsent(key,ignored->new HashSet<>()).add(language)) throw invalid();
        phonetics.add(new Phonetic(key,positions));
      } else originals.computeIfAbsent(key,ignored->new ArrayList<>()).add(positions);
    }

    void verify() {
      if (contactCount>0 && !contactMethod || contactCount>1 && !contactPreference) throw invalid();
      for (var p:phonetics)
        if (originals.getOrDefault(p.key(),List.of()).stream().noneMatch(o -> o.containsAll(p.positions())))
          throw invalid();
    }
  }
}
