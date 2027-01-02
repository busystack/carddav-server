package org.busystack.carddav;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;

import java.util.List;
import org.busystack.dav.protocol.DavException;
import org.busystack.dav.protocol.DavXml;
import org.junit.jupiter.api.Test;

class VCardTest {
  static byte[] source(String version, String extra) {
    return ("BEGIN:VCARD\r\nVERSION:"+version+"\r\nUID:urn:uuid:probe\r\nFN:Family\\, Given\r\n"
        +"N:Family;Given;;;\r\n"+extra+"\r\nEND:VCARD\r\n").getBytes(UTF_8);
  }

  static Contact valid(String version, String extra) {
    var contact = Contact.parse(source(version,extra));
    VCardRules.admit(contact,null);
    return contact;
  }

  @Test void mapsSharedFieldsAndPreservesMultiplicityAndExtensions() {
    String repeated="one.EMAIL;TYPE=home;X-TAG=\"one,two\":one@example.org\r\n"
        +"two.EMAIL;TYPE=work:two@example.org\r\nX-PROJECT;X-TEAM=A:Keeping\\, values";
    String v4 = new String(ContactQuery.convert(source("3.0",repeated+
        "\r\nBDAY:2000-02-29\r\nREV:1995-10-31T22:27:10Z\r\nTEL;TYPE=home,PREF:123"),"4.0"),UTF_8);
    assertThat(v4).contains("VERSION:4.0","FN:Family\\, Given","N:Family;Given;;;",
        "one.EMAIL;X-TAG=\"one,two\";TYPE=home:one@example.org","two.EMAIL;TYPE=work:two@example.org",
        "X-PROJECT;X-TEAM=A:Keeping\\, values","BDAY:20000229","REV:19951031T222710Z","TEL;PREF=1;TYPE=home:123");
    String v3 = new String(ContactQuery.convert(v4.getBytes(UTF_8),"3.0"),UTF_8);
    assertThat(v3).contains("VERSION:3.0","TEL;TYPE=home,PREF:123","UID:urn:uuid:probe",
        "one.EMAIL;X-TAG=\"one,two\";TYPE=home:one@example.org",
        "two.EMAIL;TYPE=work:two@example.org","X-PROJECT;X-TEAM=A:Keeping\\, values");
  }

  @Test void validButUnrepresentableFieldsFailClosed() {
    for (var extra : List.of("CLASS:PRIVATE","AGENT;VALUE=uri:mailto:a@example.com",
        "PHOTO;TYPE=JPEG;ENCODING=b:QUJD","MAILER:Example"))
      failure("3.0",extra,"4.0");
    for (var extra : List.of("EMAIL;PID=1.1:one@example.org\r\nCLIENTPIDMAP:1;urn:uuid:source",
        "EMAIL;PREF=7:a@b","ITEM.ORG;ALTID=1:Acme","RELATED:urn:a","BDAY:---03",
        "TEL;VALUE=uri:tel:+123;ext=42","ADR:;;Street;City;;;Country;;;;;;;;;;;"))
      failure("4.0",extra,"3.0");
  }

  private static void failure(String version,String extra,String target) {
    valid(version,extra);
    var content = source(version,extra);
    assertThat(ContactQuery.convert(content,version)).isEqualTo(content);
    assertThatThrownBy(()->ContactQuery.convert(content,target)).isInstanceOfSatisfying(DavException.class,e->{
      assertThat(e.status()).isEqualTo(415);
      assertThat(e.condition()).isEqualTo(Contact.card("supported-address-data-conversion"));
    });
  }

  @Test void uidTypeIsExplicitForNonUriIdentifiersAndOldBytesStayReadable() {
    byte[] legacy=source("4.0","X-OLD:kept");
    var wire=new String(legacy,UTF_8).replace("UID:urn:uuid:probe","UID:client-1");
    Contact previous=Contact.parse(wire.getBytes(UTF_8));
    assertThat(previous.uid()).isEqualTo("client-1");
    assertThatThrownBy(()->VCardRules.admit(previous,null)).isInstanceOf(DavException.class);
    Contact explicit=Contact.parse(wire.replace("UID:","UID;VALUE=text:").getBytes(UTF_8));
    VCardRules.admit(explicit,null);
    assertThat(explicit.uid()).isEqualTo(previous.uid());
    byte[] fromV3=source("3.0","X-OLD:kept");
    byte[] converted=ContactQuery.convert(fromV3,"4.0");
    assertThat(Contact.parse(converted).uid()).isEqualTo(Contact.parse(fromV3).uid());
  }

  @Test void recognizedValuesMustMatchTheirDeclaredOrDefaultType() {
    for (var extra : List.of("BDAY:not-a-date","REV:not-a-timestamp","REV:20240101",
        "REV:20240229T1122Z","CREATED:20240101T150060+2430","BDAY:20230229",
        "BDAY:--0230","BDAY:---32","BDAY:1994-12-12","BDAY:1994-12T12",
        "BDAY:T--31Z","BDAY:T2499","BDAY;VALUE=text;CALSCALE=gregorian:circa 1900",
        "ANNIVERSARY;VALUE=date:20210101","BDAY;VALUE=text;VALUE=date:1992",
        "NOTE;VALUE=uri:mailto:x","NOTE:bad\\escape","URL:relative","PHOTO:not an URI",
        "EMAIL;PREF=1;PREF=2:user@example.org","TZ;VALUE=utc-offset:+0460",
        "LANG:en_US","GENDER:X;test","TEL;VALUE=uri:12345","NOTE;CHARSET=UTF-8:hello"))
      invalid("4.0",extra);
    for (var extra : List.of("BDAY:2021-02-29","BDAY;VALUE=date-time:20210101",
        "REV:20240229T12:00:zz","PHOTO;ENCODING=b:--","BDAY;VALUE=text:yesterday"))
      invalid("3.0",extra);
    for (var extra : List.of("BDAY;VALUE=text:circa 1900","BDAY:20240229","ANNIVERSARY:--0229",
        "BDAY:---31","BDAY:T-2231","GEO:geo:37.386013\\,-122.082932","PHOTO:data:image/png;base64\\,QUJD","BDAY:--02","BDAY:1994-12","BDAY:1994",
        "BDAY:--1231T21-06","REV:20240229T235959-0100","REV:19951031T222710Z",
        "CREATED:20240229T112233","PHOTO:data:image/png;base64,iVBORw0KGgo=",
        "X-OPAQUE;X-TEST=\"a:b\":a\\v","LANG:zh-Hant","GENDER:;No comment"))
      valid("4.0",extra);
    for (var extra : List.of("BDAY:1953-10-15T23:10:00Z","REV:1997-11-15",
        "REV;VALUE=date:1997-11-15","PHOTO;ENCODING=b:QUJD")) valid("3.0",extra);
  }

  private static void invalid(String version,String extra) {
    assertThatThrownBy(()->valid(version,extra)).as(extra).isInstanceOfSatisfying(DavException.class,e->{
      assertThat(e.status()).isEqualTo(403);
      assertThat(e.condition()).isEqualTo(Contact.card("valid-address-data"));
    });
  }

  @Test void legacyEncodingAndEmailParametersMatchTheDeclaredValue() {
    for (String bad : List.of("NOTE;CHARSET=UTF-8:hello","KEY:QUJD","KEY;ENCODING=b;VALUE=text:QUJD",
        "PHOTO;VALUE=uri;ENCODING=b:https://example.org/a","EMAIL;TYPE=work,home:a@b",
        "EMAIL;TYPE=PREF,internet:a@b","EMAIL;TYPE=home,PREF,work:a@b"))
      invalid("3.0",bad);
    var text=source("3.0","KEY;VALUE=text:sample\\;value\r\nEMAIL;TYPE=internet,pref:a@b");
    VCardRules.admit(Contact.parse(text),"text/vcard;version=3.0;charset=UTF-8");
    var modern=ContactQuery.convert(text,"4.0");
    var legacy=ContactQuery.convert(modern,"3.0");
    for (var bytes : List.of(modern,legacy)) {
      var contact=Contact.parse(bytes);
      var key=contact.fields().stream().filter(f->f.name().equals("KEY")).findFirst().orElseThrow();
      assertThat(key.raw()).isEqualTo("KEY;VALUE=text");
      assertThat(VCardValues.search(key,contact.version().equals("4.0"))).containsExactly("sample;value");
    }
    failure("3.0","KEY;ENCODING=b:QUJD","4.0");
    failure("4.0","KEY:https://example.org/key","3.0");
  }

  @Test void parameterEscapingAndTypeScopeDependOnVersion() {
    var v3=valid("3.0","NOTE;X-TAG=abc^nxyz:one");
    var v4=valid("4.0","NOTE;X-TAG=abc^nxyz:one");
    var filter="<filter xmlns='"+Contact.NS+"'><prop-filter name='NOTE'><param-filter name='X-TAG'>"
        +"<text-match match-type='equals'>abc^nxyz</text-match></param-filter></prop-filter></filter>";
    var literal=DavXml.parse(filter.getBytes(UTF_8));
    var escaped=DavXml.parse(filter.replace("^n","&#10;").getBytes(UTF_8));
    assertThat(ContactQuery.matches(literal,v3)).isTrue();
    assertThat(ContactQuery.matches(literal,v4)).isFalse();
    assertThat(ContactQuery.matches(escaped,v3)).isFalse();
    assertThat(ContactQuery.matches(escaped,v4)).isTrue();
    valid("4.0","TEL;TYPE=home,voice:123\r\nRELATED;TYPE=friend:urn:uuid:one");
    invalid("4.0","EMAIL;TYPE=home,Voice:user@example.org");
    invalid("4.0","TEL;TYPE=FRIEND:123");
    invalid("4.0","BDAY;TYPE=home:19960415");
    invalid("4.0","REV;TYPE=home:20241212T121212Z");
  }

  @Test void v3ConvertsTextEscapesAndEmailPreferences() {
    invalid("3.0","NOTE:A;B");
    valid("3.0","NOTE:A\\;B");
    failure("4.0","EMAIL;TYPE=home,work:a@b","3.0");
    var source=source("4.0","NOTE:A;B\\;C\\\\;D\r\nEMAIL;PREF=1;TYPE=home:a@b\r\nEMAIL;PREF=1:c@d");
    var converted=ContactQuery.convert(source,"3.0");
    assertThat(new String(converted,UTF_8)).contains("NOTE:A\\;B\\;C\\\\\\;D",
        "EMAIL;TYPE=home,PREF:a@b","EMAIL;TYPE=internet,PREF:c@d");
    assertThat(query(Contact.parse(converted),"NOTE","A;B;C\\;D",false)).isTrue();
  }

  @Test void legacyExplicitPtextMatchesDecodedTextListsAndComponents() {
    var bytes=source("3.0","NOTE;VALUE=PTEXT:City\\, State\\nOffice\r\n"
        +"ORG;VALUE=ptext:Friends\\; Family;Division\r\nCATEGORIES;VALUE=ptext:A\\,B,C");
    for (var input:List.of(bytes,ContactQuery.convert(bytes,"4.0"))) {
      var card=Contact.parse(input);
      VCardRules.admit(card,null);
      assertThat(query(card,"NOTE","City, State\nOffice",false)).isTrue();
      assertThat(query(card,"NOTE","City\\, State\\nOffice",false)).isFalse();
      assertThat(query(card,"ORG","Friends; Family",false)).isTrue();
      assertThat(query(card,"ORG","Division",false)).isTrue();
      assertThat(query(card,"CATEGORIES","A,B",false)).isTrue();
      assertThat(query(card,"CATEGORIES","B",false)).isFalse();
      assertThat(query(card,"CATEGORIES","C",true)).isFalse();
    }
    invalid("4.0","NOTE;VALUE=ptext:unsupported");
  }

  @Test void textEscapesAndDelimitersAreDistinctAndNegationCoversTheList() {
    var card=valid("4.0","NOTE:line1\\nline2\\\\back\r\nCATEGORIES:A\\,B,C\r\n"
        +"ORG:Friends\\; Fam\r\n ily;Division\r\nPHOTO:data:image/png;base64,QUJD\r\n"
        +"item.EMAIL;TYPE=\"home,work\":a@b\r\nX-UNICODE:\uD801\uDC28");
    assertThat(query(card,"FN","Family, Given",false)).isTrue();
    assertThat(query(card,"NOTE","line1\nline2\\back",false)).isTrue();
    assertThat(query(card,"ORG","Friends; Family",false)).isTrue();
    assertThat(query(card,"ORG","Division",false)).isTrue();
    assertThat(query(card,"CATEGORIES","A,B",false)).isTrue();
    assertThat(query(card,"CATEGORIES","A",false)).isFalse();
    assertThat(query(card,"CATEGORIES","C",true)).isFalse();
    assertThat(query(card,"CATEGORIES","B",true)).isTrue();
    assertThat(query(card,"PHOTO","data:image/png;base64,QUJD",false)).isTrue();
    assertThat(query(card,"PHOTO","QUJD",false)).isFalse();
    assertThat(query(card,"X-UNICODE","\uD801\uDC00",false)).isTrue();
    assertThat(VCardRules.parameters("item.EMAIL;TYPE=\"home,work\"",true).get("TYPE"))
        .containsExactly("home","work");
  }

  private static boolean query(Contact card, String name, String value, boolean negate) {
    String hint="<x:hint><prop-filter name='IGNORE'/></x:hint>";
    String filter="<filter xmlns='"+Contact.NS+"' xmlns:x='urn:example' test='allof'>"
        +hint+"<prop-filter name='"+name+"'>"+hint+"<text-match match-type='equals' negate-condition='"
        +(negate?"yes":"no")+"'>"+value+"</text-match></prop-filter></filter>";
    var query=DavXml.parse(filter.getBytes(UTF_8));
    ContactQuery.validate(query);
    return ContactQuery.matches(query,card);
  }
}
