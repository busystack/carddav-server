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
    return version;
  }

  static String render(Element selection,byte[] content,String version) {
    String original=new String(content,StandardCharsets.UTF_8);
    String requested=version(selection);
    if(!requested.equals(version)){
      var model=Ezvcard.parse(original).first();
      original=Ezvcard.write(model).prodId(false).version(requested.equals("3.0")?
          VCardVersion.V3_0:VCardVersion.V4_0).go();
      if(original==null||original.isBlank())throw new DavException(403,card("supported-address-data"));
    }
    var wanted=children(selection,NS,"prop");
    if(wanted.isEmpty())return original;
    var result=new StringBuilder("BEGIN:VCARD\r\n");
    for(String line:original.replaceAll("\\r?\\n[ \\t]","").split("\\r?\\n")){
      int delimiter=Contact.delimiter(line,':');
      if(delimiter<1)continue;
      var key=line.substring(0,delimiter).split(";",2)[0];
      key=key.substring(key.lastIndexOf('.')+1);
      for(var property:wanted)if(key.equalsIgnoreCase(property.getAttribute("name"))){
        result.append("yes".equals(property.getAttribute("novalue"))?line.substring(0,delimiter+1):line).append("\r\n");
        break;
      }
    }
    return result.append("END:VCARD\r\n").toString();
  }

  static boolean matches(Element filter,Contact contact){
    List<Boolean> values=new ArrayList<>();
    for(var property:children(filter)){
      if(!is(property,NS,"prop-filter")||property.getAttribute("name").isEmpty())throw invalid();
      var fields=contact.fields().stream().filter(field->field.name().equalsIgnoreCase(property.getAttribute("name"))).toList();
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
            parameters.add(value.replace("^^","\0").replace("^'","\"").replace("^n","\n").replace("^N","\n").replace('\0','^'));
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
