package org.busystack.carddav;

import static org.busystack.carddav.Contact.NS;
import static org.busystack.carddav.Contact.card;
import static org.busystack.dav.protocol.DavXml.*;

import ezvcard.Ezvcard;
import ezvcard.VCardVersion;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.busystack.dav.protocol.DavException;
import org.w3c.dom.Element;

final class ContactQuery {
  private ContactQuery() {}
  static int limit(Element input) {
    try {
      int n=Integer.parseInt(scalarText(input));
      if(n<1)throw new NumberFormatException();
      return Math.min(n,1000);
    } catch(NumberFormatException ex){throw new DavException(400,null);}
  }

  static String version(Element selection) {
    String version=selection.hasAttribute("version")?selection.getAttribute("version"):"3.0";
    if (!List.of("3.0","4.0").contains(version)
        || selection.hasAttribute("content-type")&&!"text/vcard".equalsIgnoreCase(selection.getAttribute("content-type")))
      throw new DavException(403,card("supported-address-data"));
    for (var item : children(selection)) {
      if (!children(item).isEmpty()) throw new DavException(400, null);
      if (is(item, NS, "allprop") && children(selection).size() == 1) continue;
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
    try{
      var model=Ezvcard.parse(new String(content,StandardCharsets.UTF_8)).first();
      if(version.equals("3.0")&&model.getStructuredName()==null)
        model.setStructuredName(new ezvcard.property.StructuredName());
      var rendered=Ezvcard.write(model).prodId(false).version(version.equals("3.0")?
          VCardVersion.V3_0:VCardVersion.V4_0).go().getBytes(StandardCharsets.UTF_8);
      var result=Contact.parse(rendered);
      if(!result.version().equals(version)||!result.uid().equals(model.getUid().getValue()))
        throw new IllegalArgumentException("Conversion lost identity");
      return rendered;
    }catch(IllegalArgumentException|DavException invalid){
      throw new DavException(403,card("supported-address-data"));
    }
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
    var result=new StringBuilder("BEGIN:VCARD\r\n");
    for(String line:original.replaceAll("\\r?\\n[ \\t]","").split("\\r?\\n")){
      int delimiter=Contact.delimiter(line,':');
      if(delimiter<1)continue;
      var key=line.substring(0,delimiter).split(";",2)[0];
      if (key.equalsIgnoreCase("BEGIN") || key.equalsIgnoreCase("END")) continue;
      for(var property:wanted)if(Contact.matchesName(property.getAttribute("name"),key)){
        result.append("yes".equals(property.getAttribute("novalue"))?line.substring(0,delimiter+1):line).append("\r\n");
        break;
      }
    }
    return result.append("END:VCARD\r\n").toString();
  }

  // Validate even filters that happen to have no candidate fields in this collection.
  static void validate(Element filter){
    combine(filter,List.of());
    for(var prop:children(filter)){
      if(!is(prop,NS,"prop-filter")||prop.getAttribute("name").isBlank())throw invalid();
      combine(prop,List.of());
      for(var item:children(prop)){
        if(is(item,NS,"text-match"))textMatch(item,"");
        else if(is(item,NS,"is-not-defined")){
          if(children(prop).size()!=1||!children(item).isEmpty())throw invalid();
        }else if(is(item,NS,"param-filter")){
          if(item.getAttribute("name").isBlank()||children(item).size()>1)throw invalid();
          for(var parameter:children(item)){
            if(is(parameter,NS,"text-match"))textMatch(parameter,"");
            else if(!is(parameter,NS,"is-not-defined")||!children(parameter).isEmpty())throw invalid();
          }
        }else throw invalid();
      }
    }
  }

  static boolean matches(Element filter,Contact contact){
    List<Boolean> values=new ArrayList<>();
    for(var property:children(filter)){
      if(!is(property,NS,"prop-filter")||property.getAttribute("name").isEmpty())throw invalid();
      var fields=contact.fields().stream().filter(field->field.matches(property.getAttribute("name"))).toList();
      if(child(property,NS,"is-not-defined")!=null){
        if(children(property).size()!=1)throw invalid();
        values.add(fields.isEmpty());
      } else values.add(fields.stream().anyMatch(f->matchesProperty(property,f)));
    }
    return combine(filter,values);
  }

  private static boolean matchesProperty(Element property,Contact.Field field){
    var values=new ArrayList<Boolean>();
    for(var part:children(property)){
      if(is(part,NS,"text-match"))values.add(textMatch(part,field.value()));
      else if(is(part,NS,"param-filter")){
        String name=part.getAttribute("name");
        if(name.isBlank())throw invalid();
        var parameters=new ArrayList<String>();
        String raw=field.raw();
        int semicolon=Contact.delimiter(raw,';');
        while(semicolon>=0) {
          raw=raw.substring(semicolon+1);
          semicolon=Contact.delimiter(raw,';');
          String pair=semicolon<0?raw:raw.substring(0,semicolon);
          int equal=pair.indexOf('=');
          if(equal<=0||!pair.substring(0,equal).equalsIgnoreCase(name))continue;
          String rest=pair.substring(equal+1);
          int comma;
          do{
            comma=Contact.delimiter(rest,',');
            String value=comma<0?rest:rest.substring(0,comma);
            if(value.length()>=2&&value.startsWith("\"")&&value.endsWith("\""))value=value.substring(1,value.length()-1);
            parameters.add(value.replace("^^","\0").replace("^'","\"").replace("^n","\n").replace('\0','^'));
            rest=rest.substring(comma+1);
          }while(comma>=0);
        }
        var match=child(part,NS,"text-match");
        if(child(part,NS,"is-not-defined")!=null)values.add(parameters.isEmpty());
        else values.add(match==null?!parameters.isEmpty():parameters.stream().anyMatch(v->textMatch(match,v)));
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

  private static boolean textMatch(Element op,String raw) {
    if (!children(op).isEmpty()) throw invalid();
    String collation=op.getAttribute("collation");
    String target=Contact.collate(raw,collation);
    String value=Contact.collate(scalarText(op),collation);
    boolean matches=switch(op.getAttribute("match-type")){
      case "","contains" -> target.contains(value);
      case "equals" -> target.equals(value);
      case "starts-with" -> target.startsWith(value);
      case "ends-with" -> target.endsWith(value);
      default -> throw invalid();
    };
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
