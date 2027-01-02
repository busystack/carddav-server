package org.busystack.carddav;

import static org.busystack.carddav.Contact.NS;
import static org.busystack.carddav.Contact.card;
import static org.busystack.dav.protocol.DavXml.*;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.busystack.dav.protocol.DavException;
import org.w3c.dom.Element;

final class ContactQuery {
  private ContactQuery() {}
  static int limit(Element input) {
    String digits=scalarText(input);
    if (!digits.matches("[0-9]+") || !commands(input).isEmpty()) throw new DavException(400,null);
    // RFC 6352 §10.6.1 is unsigned, with no 32-bit bound. Respect zero
    // and saturate at the server limit before an integer can overflow.
    int n=0;
    for (int i=0;i<digits.length() && n<1000;i++) n=n*10+digits.charAt(i)-'0';
    return Math.min(n,1000);
  }

  static String version(Element selection) {
    String version=selection.hasAttribute("version")?selection.getAttribute("version"):"3.0";
    if (!List.of("3.0","4.0").contains(version)
        || selection.hasAttribute("content-type")&&!"text/vcard".equalsIgnoreCase(selection.getAttribute("content-type")))
      throw new DavException(403,card("supported-address-data"));
    if (!scalarText(selection).isBlank()) throw new DavException(400,null);
    var selectors = commands(selection);
    for (var item : selectors) {
      if (!commands(item).isEmpty() || !scalarText(item).isBlank()) throw new DavException(400, null);
      if (is(item, NS, "allprop") && selectors.size() == 1) continue;
      if (!is(item, NS, "prop") || item.getAttribute("name").isBlank()
          || item.hasAttribute("novalue") && !Set.of("yes", "no").contains(item.getAttribute("novalue")))
        throw new DavException(400, null);
    }
    return version;
  }

  static String negotiate(List<String> headers,String stored){
    if(headers.isEmpty())return stored;
    try{
      var ranges=org.springframework.http.MediaType.parseMediaTypes(headers);
      double best=0;
      String selected=null;
      for(String version:List.of(stored,stored.equals("4.0")?"3.0":"4.0")){
        int specificity=-1;
        double quality=0;
        for(var range:ranges){
          if(!range.includes(new org.springframework.http.MediaType("text","vcard")))continue;
          if (range.getParameters().keySet().stream().anyMatch(k ->
              !Set.of("version","charset","q").contains(k.toLowerCase(Locale.ROOT)))) continue;
          if (range.getParameter("q")!=null && !range.getParameter("q").matches("0(?:\\.[0-9]{0,3})?|1(?:\\.0{0,3})?"))
            throw new DavException(400,null);
          String requested=range.getParameter("version");
          if(requested!=null&&!version.equals(requested.replace("\"","")))continue;
          var charset=range.getCharset();
          if(charset!=null&&!charset.equals(StandardCharsets.UTF_8))continue;
          int score=(range.isWildcardType()?0:range.isWildcardSubtype()?4:8)
              +(requested==null?0:2)+(charset==null?0:1);
          if(score>specificity||score==specificity&&range.getQualityValue()>quality){
            specificity=score;
            quality=range.getQualityValue();
          }
        }
        if(quality>best){best=quality;selected=version;}
      }
      if(selected==null)throw new DavException(406,null);
      return selected;
    }catch(IllegalArgumentException malformed){throw new DavException(400,null);}
  }

  static byte[] convert(byte[] content,String version){
    return VCardConversion.convert(content,version);
  }

  static String tag(byte[] bytes){
    try{
      return "\""+HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes))+"\"";
    }catch(java.security.NoSuchAlgorithmException unavailable){throw new IllegalStateException(unavailable);}
  }

  static String render(Element selection,byte[] content,String version) {
    String original=new String(content,StandardCharsets.UTF_8);
    String requested=version(selection);
    if(!requested.equals(version))original=new String(convert(content,requested),StandardCharsets.UTF_8);
    var wanted=children(selection,NS,"prop");
    if(wanted.isEmpty())return original;
    var result=new ArrayList<String>();
    result.add("BEGIN:VCARD");
    for(String line:original.replaceAll("\\r?\\n[ \\t]","").split("\\r?\\n")){
      int delimiter=Contact.delimiter(line,':');
      if(delimiter<1)continue;
      var key=line.substring(0,delimiter).split(";",2)[0];
      if (key.equalsIgnoreCase("BEGIN") || key.equalsIgnoreCase("END")) continue;
      for(var property:wanted)if(Contact.matchesName(property.getAttribute("name"),key)){
        result.add("yes".equals(property.getAttribute("novalue"))?line.substring(0,delimiter+1):line);
        break;
      }
    }
    result.add("END:VCARD");
    return new String(VCardConversion.fold(result),StandardCharsets.UTF_8);
  }

  // RFC 4918 §17. Foreign extension subtrees do not participate in grammar or matching.
  private static final Set<String> COMMANDS = Set.of("addressbook-query","addressbook-multiget",
      "address-data","allprop","prop","filter","prop-filter","param-filter","text-match",
      "is-not-defined","limit","nresults");

  private static List<Element> commands(Element parent) {
    return children(parent).stream()
        .filter(e -> NS.equals(e.getNamespaceURI()) && COMMANDS.contains(e.getLocalName())).toList();
  }

  // RFC 6352 §§2, 10.3, 10.7. Selector cardinality matters, ordering does not.
  static void validateReport(Element root) {
    var selectors=children(root,DAV,"prop","allprop","propname","include");
    if (selectors.size()>1 || !scalarText(root).isBlank()) throw new DavException(400,null);
    for (var selector:selectors)
      if (is(selector,DAV,"include") || !scalarText(selector).isBlank()) throw new DavException(400,null);
    var selected=child(root,DAV,"prop");
    var data=selected==null?null:child(selected,NS,"address-data");
    if (data!=null) version(data);
    if (selected!=null) for (var key:children(selected))
      if (key!=data && !scalarText(key).isBlank()) throw new DavException(400,null);
    if (is(root,NS,"addressbook-query")) {
      if (!children(root,DAV,"href").isEmpty()) throw new DavException(400,null);
      var limit=child(root,NS,"limit");
      if (limit!=null && (!scalarText(limit).isBlank() || commands(limit).size()!=1))
        throw new DavException(400,null);
      if (commands(root).size()!=(limit==null?1:2)) throw new DavException(400,null);
    } else if (!commands(root).isEmpty()) throw new DavException(400,null);
  }

  // Validate even filters that happen to have no candidate fields in this collection.
  static void validate(Element filter){
    if (!scalarText(filter).isBlank()) throw invalid();
    combine(filter,List.of());
    for(var prop:commands(filter)){
      if(!is(prop,NS,"prop-filter")||prop.getAttribute("name").isBlank())throw invalid();
      if (!scalarText(prop).isBlank()) throw invalid();
      combine(prop,List.of());
      for(var item:commands(prop)){
        if(is(item,NS,"text-match"))textMatch(item,List.of(""));
        else if(is(item,NS,"is-not-defined")){
          if(commands(prop).size()!=1||!commands(item).isEmpty()||!scalarText(item).isBlank())throw invalid();
        }else if(is(item,NS,"param-filter")){
          if(item.getAttribute("name").isBlank()||commands(item).size()>1||!scalarText(item).isBlank())throw invalid();
          for(var parameter:commands(item)){
            if(is(parameter,NS,"text-match"))textMatch(parameter,List.of(""));
            else if(!is(parameter,NS,"is-not-defined")||!commands(parameter).isEmpty()||!scalarText(parameter).isBlank())throw invalid();
          }
        }else throw invalid();
      }
    }
  }

  static boolean matches(Element filter,Contact contact){
    List<Boolean> values=new ArrayList<>();
    for(var property:commands(filter)){
      if(!is(property,NS,"prop-filter")||property.getAttribute("name").isEmpty())throw invalid();
      var fields=contact.fields().stream().filter(field->field.matches(property.getAttribute("name"))).toList();
      if(child(property,NS,"is-not-defined")!=null){
        if(commands(property).size()!=1)throw invalid();
        values.add(fields.isEmpty());
      } else values.add(fields.stream().anyMatch(f->matchesProperty(property,f,contact.version().equals("4.0"))));
    }
    return combine(filter,values);
  }

  private static boolean matchesProperty(Element property,Contact.Field field,boolean v4){
    var values=new ArrayList<Boolean>();
    for(var part:commands(property)){
      if(is(part,NS,"text-match"))values.add(textMatch(part,VCardValues.search(field,v4)));
      else if(is(part,NS,"param-filter")){
        String name=part.getAttribute("name");
        if(name.isBlank())throw invalid();
        var parameters=VCardRules.parameters(field.raw(),v4).getOrDefault(name.toUpperCase(Locale.ROOT),List.of());
        var match=child(part,NS,"text-match");
        if(child(part,NS,"is-not-defined")!=null)values.add(parameters.isEmpty());
        else values.add(match==null?!parameters.isEmpty():!parameters.isEmpty() && textMatch(match,parameters));
      } else throw invalid();
    }
    return combine(property,values);
  }

  private static boolean combine(Element node,List<Boolean> values) {
    return switch(node.getAttribute("test")){
      case "","anyof" -> values.isEmpty()||values.contains(true);
      case "allof" -> !values.contains(false);
      default -> throw invalid();
    };
  }

  private static boolean textMatch(Element op,List<String> values) {
    if (!commands(op).isEmpty()) throw invalid();
    String collation=op.getAttribute("collation");
    String value=Contact.collate(scalarText(op),collation);
    boolean matches=values.stream().map(raw->Contact.collate(raw,collation)).anyMatch(target->switch(op.getAttribute("match-type")){
      case "","contains" -> target.contains(value);
      case "equals" -> target.equals(value);
      case "starts-with" -> target.startsWith(value);
      case "ends-with" -> target.endsWith(value);
      default -> throw invalid();
    });
    return switch(op.getAttribute("negate-condition")){
      case "","no" -> matches;
      case "yes" -> !matches;
      default -> throw invalid();
    };
  }

  private static DavException invalid(){
    return new DavException(403,card("supported-filter"));
  }
}
