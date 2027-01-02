package org.busystack.carddav;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.busystack.carddav.VCardTest.*;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.*;
import org.busystack.dav.protocol.DavException;
import org.busystack.dav.protocol.DavXml;
import org.junit.jupiter.api.Test;

class VCardProfileTest {
  private static byte[] document(String version,String key,String wire) {
    var lines=new ArrayList<String>();
    lines.add("BEGIN:VCARD");
    if (!key.equals("VERSION")) lines.add("VERSION:"+version);
    else lines.add(wire);
    if (!key.equals("UID")) lines.add("UID:urn:uuid:stable");
    if (!key.equals("FN")) lines.add("FN:Test");
    if (!key.equals("N")) lines.add("N:Test;;;;");
    if (key.equals("MEMBER")) lines.add("KIND:group");
    if (!key.equals("VERSION")) lines.add(wire);
    lines.add("END:VCARD");
    return (String.join("\r\n",lines)+"\r\n").getBytes(UTF_8);
  }

  @Test void legacyEnvelopeGroupsAndDelimitersRemainDistinctFromV4() {
    String body="VERSION:3.0\r\nUID:urn:contact\r\nN:Contact;;;;\r\nFN:Contact\r\n";
    var select=DavXml.parse(("<address-data xmlns='"+Contact.NS+"'><prop name='FN'/>"
        +"</address-data>").getBytes(UTF_8));
    for (var begin:List.of("BEGIN:VCARD","I-1.bEgIn:vCaRd")) {
      for (var end:List.of("END:VCARD","D2.eNd:VCARD")) {
        byte[] bytes=(begin+"\r\n\r\n"+body+end+"\r\n\r\n").getBytes(UTF_8);
        VCardRules.admit(Contact.parse(bytes),null);
        assertThat(ContactQuery.convert(bytes,"3.0")).isEqualTo(bytes);
        assertThat(ContactQuery.render(select,bytes,"3.0")).isEqualTo(begin+"\r\nFN:Contact\r\n"+end+"\r\n");
        if (begin.contains(".")||end.contains(".")) {
          assertThatThrownBy(()->ContactQuery.convert(bytes,"4.0")).isInstanceOfSatisfying(
              DavException.class,e->assertThat(e.status()).isEqualTo(415));
        } else assertThat(new String(ContactQuery.convert(bytes,"4.0"),UTF_8)).contains("VERSION:4.0");
      }
    }
    for (var version:List.of("3.0","4.0")) {
      String card="BEGIN:VCARD\r\n"+body.replace("3.0",version)+"END:VCARD\r\n";
      for (var invalid:List.of("a.b."+card,"ä."+card,"."+card,card+card,
          card.replace("FN:","\r\nFN:"),card.replace("N:Contact;;;;\r","N:Contact;;;;"))) {
        bad(invalid.getBytes(UTF_8));
      }
      for (var legacy:List.of(card.replace("\r\n","\n"),card.stripTrailing())) {
        var bytes=legacy.getBytes(UTF_8);
        bad(bytes);
        assertThat(Contact.parse(bytes).uid()).isEqualTo("urn:contact");
        assertThat(ContactQuery.render(select,bytes,version)).contains("FN:Contact");
      }
      if ("4.0".equals(version)) {
        for (var invalid:List.of("a."+card,card.replace("END:","z.END:"),
            card.replace("VERSION:","\r\nVERSION:"),card+"\r\n",card.replace("FN:","\t\r\nFN:"))) {
          bad(invalid.getBytes(UTF_8));
        }
      }
    }
  }

  @Test void propertyGrammarAndOppositeVersionExpectations() throws Exception {
    var cases=new HashSet<String>();
    try (var in=new BufferedReader(new InputStreamReader(
        Objects.requireNonNull(getClass().getResourceAsStream("/vcard-profile.tsv")),UTF_8))) {
      in.readLine();
      for (String line:in.lines().toList()) {
        var row=line.split("\t",-1);
        assertThat(row).as(line).hasSize(8);
        String version=row[0]+".0",key=row[1],wire=row[6],expected=row[7];
        String target=version.equals("4.0")?"3.0":"4.0";
        assertThat(cases.add(version+"/"+key)).as(line).isTrue();
        var bytes=document(version,key,wire);
        var contact=Contact.parse(bytes);
        VCardRules.admit(contact,"text/vcard;version="+version);
        assertThat(ContactQuery.convert(bytes,version)).as(line).isEqualTo(bytes);
        if ("415".equals(expected)) {
          assertThatThrownBy(()->ContactQuery.convert(bytes,target)).as(line)
              .isInstanceOfSatisfying(DavException.class,e->{
                assertThat(e.status()).isEqualTo(415);
                assertThat(e.condition()).isEqualTo(Contact.card("supported-address-data-conversion"));
              });
        } else {
          String converted=new String(ContactQuery.convert(bytes,target),UTF_8);
          assertThat(converted.lines().toList()).as(line)
              .containsOnlyOnce("=".equals(expected)?wire:expected);
        }
        // VALUE cannot conflict with the registered default or the selected explicit type.
        bad(document(version,key,wire.replaceFirst(key,key+";VALUE=boolean")));
        if (row[3].equals("0–1") || row[3].equals("1")) bad(document(version,key,wire+"\r\n"+wire));
        if (row[3].startsWith("1")) bad(new String(bytes,UTF_8).replace(wire+"\r\n","").getBytes(UTF_8));
      }
    }
    assertThat(cases).hasSize(86);
  }

  private static void bad(byte[] bytes) {
    assertThatThrownBy(()->VCardRules.admit(Contact.parse(bytes),null)).as(new String(bytes,UTF_8))
        .isInstanceOfSatisfying(DavException.class,e->assertThat(e.status()).isEqualTo(403));
  }

  @Test void legacySourceContextAndValueRestrictionsSurviveVersionChanges() {
    for (String context:List.of("LDAP:LDAP","ldap:ldaps","http:HTTPS","FTP:ftp","x-dir:https"))
      valid("3.0","SOURCE;CONTEXT="+context+"://example.com/feed");
    for (String bad:List.of("SOURCE;CONTEXT=LDAP:https://example.com",
        "SOURCE;CONTEXT=HTTP:ldap://example.com","SOURCE;CONTEXT=foo:bar:missing",
        "X-V;VALUE=integer:1,2","X-V;VALUE=date:20240229,20240301",
        "X-V;VALUE=float:1.5,2.5","X-V;VALUE=boolean:true,false","NOTE;X-ſ=abc:one"))
      bad(source("3.0",bad));
    bad(source("4.0","NOTE;X-ı=abc:one"));
    var cases=Map.of("X-D;VALUE=date:2000-02-29","X-D;VALUE=date:20000229",
        "X-D;VALUE=date-time:1996-10-12t15:04:05-03:30","X-D;VALUE=date-time:19961012T150405-0330",
        "X-T;VALUE=time:12:12:12z","X-T;VALUE=time:121212Z",
        "X-Z;VALUE=utc-offset:-04:30","X-Z;VALUE=utc-offset:-0430",
        "REV:1996-10-12t15:04:05z","REV:19961012T150405Z");
    for (var pair:cases.entrySet()) {
      var modern=ContactQuery.convert(source("3.0",pair.getKey()),"4.0");
      assertThat(new String(modern,UTF_8)).contains("\r\n"+pair.getValue()+"\r\n");
      var legacy=ContactQuery.convert(modern,"3.0");
      assertThat(ContactQuery.convert(legacy,"4.0")).isEqualTo(modern);
    }
    for (String extra:List.of("X-T;VALUE=time:12:12:12,45","X-D;VALUE=date-time:2012-12-01T12:12:12,45",
        "X-N;VALUE=integer:9223372036854775808","SOURCE;CONTEXT=LDAP:ldap://example.com/")) {
      valid("3.0",extra);
      assertThatThrownBy(()->ContactQuery.convert(source("3.0",extra),"4.0"))
          .isInstanceOfSatisfying(DavException.class,e->assertThat(e.status()).isEqualTo(415));
    }
    String pref=new String(ContactQuery.convert(source("4.0","EMAIL;PREF=01:a@b"),"3.0"),UTF_8);
    assertThat(pref).contains("EMAIL;TYPE=internet,PREF:a@b");
  }

  @Test void legacyInstantMessagingUsesTypeTokensAndMapsPreferenceInBothDirections() {
    String wire="id.IMPP;TYPE=personal,x-custom,PREF:im:alice@example.org";
    var classic=source("3.0",wire);
    VCardRules.admit(Contact.parse(classic),null);
    var modern=ContactQuery.convert(classic,"4.0");
    assertThat(new String(modern,UTF_8)).contains("\r\nid.IMPP;PREF=1;TYPE=personal,x-custom:im:alice@example.org\r\n");
    assertThat(new String(ContactQuery.convert(modern,"3.0"),UTF_8)).contains("\r\n"+wire+"\r\n");
    for (String parameter:List.of("VALUE=uri","X-extra=a","PREF=1","LANGUAGE=en","TYPE=a b"))
      bad(source("3.0","id.IMPP;"+parameter+":im:alice@example.org"));
    for (String parameter:List.of("PREF=2","X-extra=a","SERVICE-TYPE=im"))
      assertThatThrownBy(()->ContactQuery.convert(source("4.0","IMPP;"+parameter+":im:alice@example.org"),"3.0"))
          .isInstanceOfSatisfying(DavException.class,e->assertThat(e.status()).isEqualTo(415));
  }

  @Test void calendarLinksRetainTheDefaultSelectionAndEveryOtherOccurrence() {
    for (var entry:Map.of("FBURL","https://cal.example.org/free.ifb","CALURI","https://cal.example.org/main.ics",
        "CALADRURI","mailto:calendar@example.org").entrySet()) {
      String name=entry.getKey(),value=entry.getValue(),other=name+":https://example.org/other";
      String before=name+";TYPE=PREF:"+value+"\r\n"+other;
      var classic=source("3.0",before);
      VCardRules.admit(Contact.parse(classic),null);
      var modern=ContactQuery.convert(classic,"4.0");
      assertThat(new String(modern,UTF_8)).contains("\r\n"+name+";PREF=1:"+value+"\r\n"+other+"\r\n");
      assertThat(new String(ContactQuery.convert(modern,"3.0"),UTF_8)).contains("\r\n"+before+"\r\n");
      for (String invalid:List.of(";PREF",";PREF=1",";TYPE=home",";TYPE=pref,pref"))
        bad(source("3.0",name+invalid+":"+value));
      assertThatThrownBy(()->ContactQuery.convert(source("4.0",name+";PREF=2:"+value),"3.0"))
          .isInstanceOfSatisfying(DavException.class,e->assertThat(e.status()).isEqualTo(415));
    }
    String cap="CAPURI;TYPE=pref:https://example.org/calendar";
    valid("3.0",cap);
    assertThatThrownBy(()->ContactQuery.convert(source("3.0",cap),"4.0"))
        .isInstanceOfSatisfying(DavException.class,e->assertThat(e.status()).isEqualTo(415));
  }

  @Test void geographicBoundsAndParameterOrderAreExact() {
    for (String ok:List.of("90,180","-90.00,-180.0","08.2,003.1,10;CRS=WGS84;U=2.5",
        "1,2;u=0;foo=test%20data;foo","-145,270;crs=x-test","0008.2,00003.1,10;crs=x-test"))
      valid("4.0","GEO:gEO:"+ok);
    for (String bad:List.of("91,0","0,-180.000000000000000001","1,180.1,0;crs=wgs84",
        "0008.2,00003.1,10;CRS=WGS84;U=2.5","-090,1","00,0001","01,-0000;crs=wgs84",
        "90.0000000000000000001,0","1","1,2,3,4","1,2,",",2","1,+2","1,2;u=-3","1,2;u=",
        "1,2;u=1;U=2","1,2;foo;crs=WGS84","1,2;u=1;crs=wgs84","1,2;crs=",
        "1,2;crs=wgs84;CRS=wrong","1,2;foo=bad/value","1,2;bad=")) {
      bad(source("4.0","GEO:geo:"+bad));
      bad(source("4.0","ADR;GEO=\"geo:"+bad+"\":;;Road;;;;"));
    }
    for (String bad:List.of("-90.0000000000000000001;1","90;180.000000000000000001","+91;0","0;-181"))
      bad(source("3.0","GEO:"+bad));
    valid("3.0","GEO:+090;-000180.000");
    for (var pair:Map.of("+090;-000180.000","90\\,-180.000","-000.10;00000","-0.10\\,0",
        "08.2;-003.1","08.2\\,-003.1").entrySet()) {
      var modern=ContactQuery.convert(source("3.0","GEO:"+pair.getKey()),"4.0");
      assertThat(new String(modern,UTF_8)).contains("\r\nGEO:geo:"+pair.getValue()+"\r\n");
      var back=ContactQuery.convert(source("4.0","GEO:geo:"+pair.getValue()+";CRS=wGs84"),"3.0");
      assertThat(new String(back,UTF_8)).contains("\r\nGEO:"+pair.getValue().replace("\\,",";")+"\r\n");
    }
    for (String params:List.of(";crs=x-test",";crs=wgs84;u=0",";u=2",";label=one"))
      assertThatThrownBy(()->ContactQuery.convert(source("4.0","GEO:geo:1\\,2"+params),"3.0"))
          .isInstanceOfSatisfying(DavException.class,e->assertThat(e.status()).isEqualTo(415));
    valid("4.0","CLIENTPIDMAP:1;urn:example:a\\,b");
    bad(source("4.0","CLIENTPIDMAP:1;urn:example:雪"));
  }

  @Test void explicitLanguagesAndAlternativesRespectOpaqueIdentity() {
    for (String tag:List.of("zh-Hant-TW","zh-cmn-Hans-CN","zh-min-nan","de-CH-1901","sl-rozaj-biske-1994","x-private-private",
        "en-a-foo-b-foo-x-a-a","en-2-abc","en-u-us-7-abc","en-2-repeat-repeat",
        "en-2-repeat-a-repeat","i-klingon","en-GB-oed")) {
      valid("4.0","LANG:"+tag);
      valid("3.0","NOTE;LANGUAGE="+tag+":One");
    }
    for (String tag:List.of("zh-cmn-yue","abcd-cmn","de-1996-1996","sl-rozaj-ROZAJ","en-u-currency-U-other",
        "en-A-foo-a-bar","en-7-twice-7-again","en-2","en--GB","en-","a","x-")) {
      bad(source("4.0","LANG:"+tag));
      bad(source("4.0","NOTE;LANGUAGE="+tag+":One"));
    }
    valid("4.0","BDAY;ALTID=:20010101\r\nBDAY;ALTID=\"\";VALUE=text:First day of the year");
    for (String extra:List.of("BDAY:20010101\r\nBDAY;ALTID=:20010102",
        "BDAY;ALTID=:20010101\r\nBDAY:20010102","BDAY;ALTID=1:20010101\r\nBDAY;ALTID=01:20010102",
        "X-D;VALUE=date:20010101,20020202","X-F;VALUE=float:1.5,2.5",
        "X-T;VALUE=time:121212,12","X-N;VALUE=integer:1,2")) bad(source("4.0",extra));
    for (String version:List.of("3.0","4.0"))
      valid(version,"CATEGORIES:a,b\r\nNICKNAME:A,B\r\nADR:;;A,B;;;;");
  }

  @Test void groupedTimestampsPreserveEveryDateAndOffsetComponent() {
    var dates=Map.of("2000-02-29","20000229","2024-12-31","20241231","2100-03-01","21000301");
    var zones=Map.of("","","z","Z","+05:45","+0545","-03:30","-0330");
    for (String group:List.of("","A.","work-2.")) {
      for (String key:List.of("REV","BDAY")) {
        String before=group+key+(key.equals("BDAY")?";VALUE=date-time":"")+":";
        for (var date:dates.entrySet()) {
          for (var zone:zones.entrySet()) {
            String wire=before+date.getKey()+"t12:59:01"+zone.getKey();
            String expected=date.getValue()+"T125901"+zone.getValue();
            var modern=ContactQuery.convert(source("3.0",wire),"4.0");
            assertThat(new String(modern,UTF_8).lines()).containsOnlyOnce(group+key+":"+expected);
            var classic=ContactQuery.convert(modern,"3.0");
            assertThat(new String(classic,UTF_8).lines()).containsOnlyOnce(before+expected);
          }
        }
        for (String invalid:List.of("1900-02-29T00:00:00","2100-02-29T23:00:00",
            "2000-02-29T24:00:00","2024-12-31T23:59:00+00:60"))
          bad(source("3.0",before+invalid));
      }
    }
  }

  @Test void patchTargetsDoNotOverlapOrTraverseStandardArrays() {
    String format="JSPROP;JSPTR=\"%s\":true";
    valid("4.0",String.join("\r\n",List.of(format.formatted("a"),format.formatted("ab"),
        format.formatted("a~1b"),format.formatted("phones/1/x"),format.formatted("phones/1/y"))));
    for (String path:List.of("name/components/0/value","addresses/home/components/1",
        "/organizations/company/units/1","anniversaries/birth/place/components/0","a~2b"))
      bad(source("4.0",format.formatted(path)));
    for (String path:List.of("example.com:item","/example.com:item","example.com:item/child")) {
      String a=format.formatted("example.com:item"), b="Other."+format.formatted(path);
      bad(source("4.0",a+"\r\n"+b));
      bad(source("4.0",b+"\r\n"+a));
    }
    bad(source("4.0","JSPROP;JSPTR=\"test\":{\"a\":1\\,\"a\":2}"));
    valid("4.0","JSPROP;JSPTR=\"test\":{\"a\":1\\,\"b\":2}");
  }

  @Test void typedExtensionsAndModernParameterRelationships() {
    for (String ok:List.of("SOCIALPROFILE;SERVICE-TYPE=Example;VALUE=text:Alice",
        "IMPP;USERNAME=Alice;SERVICE-TYPE=XMPP:xmpp:a@b","GRAMGENDER;LANGUAGE=en:feminine\r\nGRAMGENDER;LANGUAGE=de:neuter",
        "PRONOUNS;PREF=2;LANGUAGE=en:they/them","NOTE;AUTHOR=\"mailto:test@example.org\";AUTHOR-NAME=Test:Hi",
        "NOTE;CREATED=20240229T100000Z;DERIVED=TRUE:hello","HOBBY;LEVEL=low;INDEX=1:Playing",
        "NOTE;PROP-ID="+"A".repeat(255)+":Hello","ADR;CC=US;LABEL=Store;GEO=\"geo:37.8,-122.2\";TZ=Pacific:;;Street;City;;;USA",
        "PHOTO;MEDIATYPE=image/png:https://example.org/png","X-TEST;VALUE=integer:-123456",
        "X-TEST;VALUE=float:9.25","X-TEST;VALUE=time:0830","X-TEST;VALUE=boolean:FALSE",
        "ADR;ALTID=a:;;Street;City;;;US\r\nADR;ALTID=a;PHONETIC=script;SCRIPT=Latn:;;Road;;;;"))
      valid("4.0",ok);
    for (String nope:List.of("SOCIALPROFILE;VALUE=text:user","SOCIALPROFILE;SERVICE-TYPE=X;USERNAME=u;VALUE=text:u",
        "SOCIALPROFILE;SERVICE-TYPE=A;SERVICE-TYPE=B:https://example.org/","URL;USERNAME=a:https://test.example/a",
        "LANGUAGE;LANGUAGE=en:en","GRAMGENDER:two words","GRAMGENDER;LANGUAGE=en:neuter\r\nGRAMGENDER;LANGUAGE=EN:common",
        "NOTE;GROUP=item1:hi","NOTE;AUTHOR=not-uri:x","NOTE;AUTHOR-NAME=\"\":x","NOTE;DERIVED=yes:a",
        "NOTE;CREATED=20230229T090000:a","NOTE;PROP-ID=:x","NOTE;PROP-ID="+"A".repeat(256)+":x",
        "NOTE;PROP-ID=1:x\r\nNOTE;PROP-ID=1:y","NOTE;PROP-ID=x.y:x","NOTE;CC=US:a",
        "NOTE;PHONETIC=ipa:hi","NOTE;MEDIATYPE=image/png:a","ADR;CC=USA:;;Street;City;;;US",
        "ADR;GEO=\"relative\":;;Street;City;;;US","ADR;PHONETIC=ipa;ALTID=1:;;Street;City;;;US",
        "ADR;ALTID=a:;;Street;City;;;US\r\nADR;ALTID=a;PHONETIC=script:;;Road;;;;",
        "ADR;ALTID=a:;;Street;City;;;US\r\nADR;ALTID=a;PHONETIC=ipa:Postbox;;;;;;",
        "ADR:;;Street;City;;;US;extra","HOBBY;INDEX=0:Cooking","HOBBY;LEVEL=expert:Cooking",
        "EXPERTISE;LEVEL=high:Cooking","NOTE;LEVEL=expert:Hi","PHOTO;MEDIATYPE=text:https://example.org/a",
        "X-TEST;VALUE=boolean:yes","X-TEST;VALUE=time:2460","X-TEST;VALUE=float:1e2","X-TEST;VALUE=integer:1.1",
        "XML:<missing/>","XML:<note xmlns=\"urn:ietf:params:xml:ns:vcard-4.0\"/>","XML:<broken",
        "BDAY;PREF=1:20240229","REV;ALTID=a:20240229T100000Z","KIND;PID=2:group"))
      bad(source("4.0",nope));
    for (String nope:List.of("PHOTO;ENCODING=b:QQ","BDAY:2024-0229","BDAY:202402-29",
        "GEO;TYPE=home:12;20","NOTE;PREF=1:x","NOTE;TYPE=home:Other","PROFILE;VALUE=text:VCARD"))
      bad(source("3.0",nope));
  }

  @Test void inlineAgentBoundariesAndIntegerRanges() {
    String agent="AGENT:BEGIN\\:VCARD\\nVERSION\\:3.0\\nN\\:Agent\\;Ann\\nFN\\:Ann Agent\\nEND\\:VCARD\\n";
    valid("3.0",agent);
    for (var malformed:List.of("AGENT:just text",agent.replace("3.0","4.0"),
        agent.replace("FN\\:Ann Agent\\n",""),agent.replace("\\;",";"),agent.replace("\\:"," :")))
      bad(source("3.0",malformed));
    String values="-9223372036854775808,+9223372036854775807";
    for (String endpoint:values.split(",")) valid("4.0","X-COUNT;VALUE=integer:"+endpoint);
    byte[] historical=source("4.0","X-COUNT;VALUE=integer:"+values);
    var numbers=Contact.parse(historical);
    bad(historical);
    assertThat(VCardValues.search(numbers.fields().getLast(),true)).containsExactly("-9223372036854775808","+9223372036854775807");
    for (String bad:List.of("9223372036854775808","-9223372036854775809","1,","1,2.3"))
      bad(source("4.0","X-COUNT;VALUE=integer:"+bad));
  }

  @Test void coordinatesTimeZoneCaretMediaAndMultibyteFolding() {
    String note="É𐐀雪".repeat(50);
    String png="iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==";
    byte[] legacy=source("3.0","TZ:+01:30\r\nGEO:90.0;-180.0\r\nNOTE;X-TAG=a^nb:"+note
        +"\r\nPHOTO;TYPE=PNG;ENCODING=b:"+png);
    String modern=new String(ContactQuery.convert(legacy,"4.0"),UTF_8);
    for (String line:modern.split("\r\n")) assertThat(line.getBytes(UTF_8).length).isLessThanOrEqualTo(75);
    assertThat(modern.replace("\r\n ","")).contains("NOTE;X-TAG=a^^nb:"+note,
        "TZ;VALUE=utc-offset:+0130","GEO:geo:90.0\\,-180.0","PHOTO:data:image/png;base64\\,"+png);
    var restored=new String(ContactQuery.convert(modern.getBytes(UTF_8),"3.0"),UTF_8).replace("\r\n ","");
    assertThat(restored).contains("NOTE;X-TAG=a^nb:"+note,"GEO:90.0;-180.0","TZ:+01:30","PHOTO;VALUE=uri:data:image/png;base64,"+png);
    for (String extra:List.of("GEO:geo:1\\,2\\,3","GEO:geo:1\\,2;u=1","TZ;VALUE=uri:https://example.org/zone",
        "NOTE;X-PARAM=one^ntwo:Hi","NOTE;X-PARAM=one^'two:Hi"))
      assertThatThrownBy(()->ContactQuery.convert(source("4.0",extra),"3.0"))
          .isInstanceOfSatisfying(DavException.class,e->assertThat(e.status()).isEqualTo(415));
  }

  @Test void explicitEmptyOptionsAndNonAsciiIdentifiersCannotAdoptQueryDefaults() {
    var contact=valid("4.0","item.EMAIL;TYPE=work:user@Éxample.org");
    String xml="<filter xmlns='"+Contact.NS+"'><prop-filter name='item.EMAIL'>"
        +"<text-match>éxample</text-match></prop-filter></filter>";
    for (var attributes:List.of(""," collation='default'"," collation='i;unicode-casemap'")) {
      var filter=DavXml.parse(xml.replace("text-match>é","text-match"+attributes+">é").getBytes(UTF_8));
      ContactQuery.validate(filter);
      assertThat(ContactQuery.matches(filter,contact)).isTrue();
    }
    var carets=Map.of("^^n","^n","^^^n","^\n","^'","\"","^x","^x","^N","^N","^","^","^^^^","^^");
    for (var pair:carets.entrySet()) {
      String raw="NOTE;X-TEST="+pair.getKey();
      assertThat(VCardRules.parameters(raw,true).get("X-TEST")).containsExactly(pair.getValue());
      assertThat(VCardRules.parameters(raw,false).get("X-TEST")).containsExactly(pair.getKey());
    }
    for (var id:List.of(""," ","*","**","i;octet","ı;ascii-casemap","i;unıcode-casemap",
        "i;aſcii-casemap","i;"+"x".repeat(253))) {
      var filter=DavXml.parse(xml.replace("text-match>é","text-match collation='"+id+"'>é").getBytes(UTF_8));
      assertThatThrownBy(()->ContactQuery.validate(filter)).isInstanceOfSatisfying(DavException.class,e->{
        assertThat(e.status()).isEqualTo(403);
        assertThat(e.condition()).isEqualTo(Contact.card("supported-collation"));
      });
    }
    for (var invalid:List.of(xml.replace("filter xmlns","filter test='' xmlns"),
        xml.replace("prop-filter name","prop-filter test='' name"),
        xml.replace("text-match>é","text-match match-type=''>é"),
        xml.replace("text-match>é","text-match negate-condition=''>é"),
        xml.replace("item.EMAIL","item.EMAıL"),xml.replace("item.EMAIL","item.a.EMAIL"),
        xml.replace("</prop-filter>","<param-filter name='TYPE.'></param-filter></prop-filter>"))) {
      var filter=DavXml.parse(invalid.getBytes(UTF_8));
      assertThatThrownBy(()->ContactQuery.validate(filter)).isInstanceOfSatisfying(
          DavException.class,e->assertThat(e.condition()).isEqualTo(Contact.card("supported-filter")));
    }
    var invalid=DavXml.parse(("<address-data xmlns='"+Contact.NS
        +"'><prop name='EMAıL'/></address-data>").getBytes(UTF_8));
    assertThatThrownBy(()->ContactQuery.version(invalid)).isInstanceOfSatisfying(
        DavException.class,e->assertThat(e.status()).isEqualTo(400));
  }

  @Test void collationAndNegationForEveryMatchOperation() {
    var names=Map.of("equals","åSA, 雪","contains","åSA,","starts-with","åS","ends-with","åSA, 雪");
    for (String version:List.of("3.0","4.0")) {
      var card=valid(version,"a.NICKNAME:Åsa\\, 雪,Tim\r\nb.NICKNAME:Other");
      for (var entry:names.entrySet()) for (boolean negate:List.of(false,true))
        for (String collation:List.of("default","i;ascii-casemap","i;unicode-casemap")) {
          String filter="<filter xmlns='"+Contact.NS+"'><prop-filter name='a.NICKNAME'><text-match collation='"
              +collation+"' match-type='"+entry.getKey()+"' negate-condition='"+(negate?"yes":"no")+"'>"
              +entry.getValue()+"</text-match></prop-filter></filter>";
          var xml=DavXml.parse(filter.getBytes(UTF_8));
          ContactQuery.validate(xml);
          assertThat(ContactQuery.matches(xml,card)).as(filter).isEqualTo(negate==collation.contains("ascii"));
        }
    }
  }

  @Test void addressLabelsRequireAnUnambiguousAssociationInBothDirections() {
    var adr="item.ADR;TYPE=home:;;Street;City;;;Country";
    var label="item.LABEL;TYPE=home:Office\\, West\\nStreet\\; City";
    var modern=ContactQuery.convert(source("3.0",adr+"\r\n"+label),"4.0");
    assertThat(new String(modern,UTF_8).replace("\r\n ",""))
        .contains("item.ADR;TYPE=home;LABEL=\"Office, West\\nStreet; City\":;;Street;City;;;Country");
    var original=Contact.parse(modern);
    assertThat(VCardRules.parameters(original.fields().getLast().raw(),true).get("LABEL"))
        .containsExactly("Office, West\nStreet; City");
    assertThat(new String(ContactQuery.convert(modern,"3.0"),UTF_8)).contains(label,adr);
    for (String mismatch:List.of(label,adr+"\r\n"+adr+"\r\n"+label,adr+"\r\n"+label.replace("home","work"),
        adr+"\r\n"+label.replace("item.","other."),adr+"\r\n"+label+"\r\n"+label)){
      assertThatThrownBy(()->ContactQuery.convert(source("3.0",mismatch),"4.0"))
          .isInstanceOfSatisfying(DavException.class,e->assertThat(e.status()).isEqualTo(415));
    }
  }

  @Test void parameterGrammarExamples() {
    var date=valid("4.0","BDAY;CALSCALE=gregorian:20000229");
    assertThat(date.version()).isEqualTo("4.0");
    var extended=valid("4.0","ADR;JSCOMPS=\"s,\\, ;10;s, ;11;3\":;;54321 Oak St;Reston;;;;;;;54321;Oak St;;;;;;\r\n"
        +"SOCIALPROFILE;SERVICE-TYPE=\"Mastodon\":https://example.com/@foo");
    assertThat(VCardRules.parameters(extended.fields().getLast().raw(),true).get("SERVICE-TYPE"))
        .containsExactly("Mastodon");
    for (var bad:List.of("NOTE;TZ=GMT:one","NOTE;LABEL=hello:one","NOTE;SCRIPT=Lat:one",
        "BDAY;CALSCALE=gregorian:T235959","BDAY;INDEX=1:20000229","NOTE;GEO=\"geo:1,2\":one",
        "ADR;ALTID=1:;;Street;;;;\r\nADR;ALTID=1;PHONETIC=ipa;LANGUAGE=fr:;;a;;;;\r\n"
            +"ADR;ALTID=1;PHONETIC=ipa;LANGUAGE=FR:;;b;;;;"))
      bad(source("4.0",bad));
    valid("4.0","ORG;SORT-AS=\"Alpha,Beta\":Alpha;Beta");
    bad(source("4.0","ORG;SORT-AS=\"Alpha,Beta\":Alpha"));
    bad(source("4.0","HOBBY;INDEX=9223372036854775808:Cooking"));
    valid("3.0","SOURCE;CONTEXT=LDAP:ldap://example.com/directory");
    bad(source("3.0","NOTE;CONTEXT=LDAP:one"));
    for (String rank:List.of("1","99","100","02")) valid("4.0","EMAIL;PREF="+rank+":a@b");
    for (String kind:List.of("billing","delivery")) {
      valid("4.0","ADR;TYPE="+kind+":;;Road;;;;");
      bad(source("4.0","EMAIL;TYPE="+kind+":a@b"));
    }
    for(String mime:List.of("audio/mpeg","image/jpeg")) {
      String property=mime.startsWith("audio")?"SOUND":"PHOTO";
      String modern=property+";MEDIATYPE="+mime+":https://example.org/a";
      var legacy=ContactQuery.convert(source("4.0",modern),"3.0");
      assertThat(new String(legacy,UTF_8)).contains(property+";TYPE="+mime.split("/")[1]+";VALUE=uri:https://example.org/a");
      assertThat(new String(ContactQuery.convert(legacy,"4.0"),UTF_8)).contains(modern);
    }
  }

  @Test void absenceEmptyValuesAndOccurrenceScopedBooleanTests() {
    var checks=Map.of(
        "<prop-filter name='X-MISSING'><is-not-defined/></prop-filter>",true,
        "<prop-filter name='NOTE'><is-not-defined/></prop-filter>",false,
        "<prop-filter name='NOTE'><text-match match-type='equals'/></prop-filter>",true,
        "<prop-filter name='X-MISSING'><text-match negate-condition='yes'>none</text-match></prop-filter>",false,
        "<prop-filter name='a.EMAIL'><param-filter name='TYPE'><is-not-defined/></param-filter></prop-filter>",false,
        "<prop-filter name='a.EMAIL'><param-filter name='X-SERVICE'><is-not-defined/></param-filter></prop-filter>",true,
        "<prop-filter name='b.EMAIL'><text-match>personal</text-match></prop-filter>",false,
        "<prop-filter name='email' test='allof'><text-match>personal</text-match><param-filter name='type'>"
            +"<text-match>work</text-match></param-filter></prop-filter>",false,
        "<prop-filter name='EMAIL' test='anyof'><text-match>personal</text-match><param-filter name='TYPE'>"
            +"<text-match>work</text-match></param-filter></prop-filter>",true);
    for(String version:List.of("3.0","4.0")){
      var card=valid(version,"a.EMAIL;TYPE=home:personal@example.org\r\nb.EMAIL;TYPE=work:other@example.org\r\nNOTE:");
      for(var check:checks.entrySet()){
        var filter=DavXml.parse(("<filter xmlns='"+Contact.NS+"'>"+check.getKey()+"</filter>").getBytes(UTF_8));
        ContactQuery.validate(filter);
        assertThat(ContactQuery.matches(filter,card)).as(check.getKey()).isEqualTo(check.getValue());
      }
    }
  }

  @Test void negotiationRespectsSpecificExclusionsAndQuality() {
    for(String stored:List.of("3.0","4.0")) {
      String other=stored.equals("3.0")?"4.0":"3.0";
      assertThat(ContactQuery.negotiate(List.of(),stored)).isEqualTo(stored);
      assertThat(ContactQuery.negotiate(List.of("text/*","text/vcard;version="+stored+";q=0"),stored)).isEqualTo(other);
      assertThat(ContactQuery.negotiate(List.of("text/vcard;version="+other+";q=0.990",
          "text/vcard;version="+stored+";q=0.8"),stored)).isEqualTo(other);
      for(String invalid:List.of("text/vcard;charset=ISO-8859-1","text/vcard;version=2.1","text/vcard;q=0",
          "text/vcard;unrecognized=true","application/json"))
        assertThatThrownBy(()->ContactQuery.negotiate(List.of(invalid),stored))
            .isInstanceOfSatisfying(DavException.class,e->assertThat(e.status()).isEqualTo(406));
      assertThatThrownBy(()->ContactQuery.negotiate(List.of("text/vcard;q=0.2001"),stored))
          .isInstanceOfSatisfying(DavException.class,e->assertThat(e.status()).isEqualTo(400));
    }
  }

  // IANA vCard Elements catalogue, 2026-01-13. Independent wire examples,
  // including the registered parameter values outside the original RFC.
  @Test void registeredValuesAndCrossPropertyConstraints() {
    for (String kind:List.of("individual","group","org","location","application","device"))
      valid("4.0","KIND:"+kind);
    for (String gender:List.of("animate","common","feminine","inanimate","masculine","neuter"))
      valid("4.0","GRAMGENDER:"+gender);
    for (String token:List.of("text","voice","fax","cell","video","pager","textphone","main-number")){
      valid("4.0","TEL;TYPE=work,"+token+";VALUE=uri:tel:+12025550123");
      bad(source("4.0","EMAIL;TYPE="+token+":a@example.org"));
    }
    for (String token:List.of("contact","acquaintance","friend","met","co-worker","colleague",
        "co-resident","neighbor","child","parent","sibling","spouse","kin","muse","crush",
        "date","sweetheart","me","agent","emergency")){
      valid("4.0","RELATED;TYPE="+token+":urn:uuid:contact");
      bad(source("4.0","TEL;TYPE="+token+":123"));
    }
    for (String token:List.of("billing","delivery")){
      valid("4.0","ADR;TYPE=home,"+token+":;;Street;City;;;US");
      bad(source("4.0","EMAIL;TYPE="+token+":a@example.org"));
    }
    for (String token:List.of("ipa","jyut","piny","script;SCRIPT=Latn"))
      valid("4.0","ADR;ALTID=1:;;Street;City;;;US\r\nADR;ALTID=1;PHONETIC="+token+":;;Road;;;;");
    for (String token:List.of("high","medium","low"))
      for (String property:List.of("HOBBY","INTEREST"))
        valid("4.0",property+";LEVEL="+token+":Cooking");
    for (String token:List.of("beginner","average","expert"))
      valid("4.0","EXPERTISE;LEVEL="+token+":Cooking");
    valid("4.0","BDAY;CALSCALE=gregorian:20240229");
    valid("4.0","CONTACT-URI;PREF=1:tel:+12025550123\r\nCONTACT-URI:HTTPS://example.test/form");
    valid("4.0","CONTACT-URI:http://example.test/form\r\nCONTACT-URI;PREF=2:mailto:a@example.test");
    for (String invalid:List.of("CONTACT-URI:tel:+12025550123",
        "CONTACT-URI;PREF=1:tel:+12025550123\r\nCONTACT-URI:xmpp:a@example.test",
        "CONTACT-URI:https://example.test/form\r\nCONTACT-URI:mailto:a@example.test"))
      bad(source("4.0",invalid));
  }

  @Test void registeredExtensionValueTypesHaveIndependentBoundaries() {
    for (String fixture:List.of("boolean:TRUE","date:20240229","date-and-or-time:--0229",
        "date-time:20240229T120000Z","float:+12.5","integer:42","language-tag:zh-Hant-TW",
        "text:Cafè\\, tea","time:235960","timestamp:20240229T120000Z","uri:https://example.test/",
        "utc-offset:-0615")) valid("4.0","X-EXT;VALUE="+fixture);
    for (String fixture:List.of("boolean:1","date:20230229","date-and-or-time:--0230",
        "date-time:20240229","float:1e4","integer:42.1","language-tag:en_US",
        "text:bad\\escape","time:246000","timestamp:--0229T120000Z","uri:/relative",
        "utc-offset:-2460","unknown:reserved")) bad(source("4.0","X-EXT;VALUE="+fixture));
  }
}
