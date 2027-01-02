package org.busystack.carddav;

import static org.assertj.core.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.busystack.dav.account.AccountService;
import org.busystack.dav.http.HttpDateValues;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.w3c.dom.Element;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "busystack.public-base-url=https://calendar.example/team",
      "busystack.issuer=https://calendar.example/team",
      "busystack.dav.digest-enabled=true"
    })
@org.springframework.test.annotation.DirtiesContext(
    classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@Testcontainers
class AddressBooksIT {
  @Container
  static final PostgreSQLContainer POSTGRES =
      org.busystack.dav.testing.LoopbackContainers.postgres();

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
    registry.add("server.ssl.enabled", () -> true);
    registry.add(
        "server.ssl.key-store", () -> org.busystack.dav.testing.TestTls.instance().keyStore());
    registry.add(
        "server.ssl.key-store-password",
        () -> org.busystack.dav.testing.TestTls.instance().password());
  }

  @LocalServerPort int port;
  @Autowired AccountService accounts;
  @Autowired JdbcTemplate jdbc;
  @Autowired AddressBooks controller;
  @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
  UUID alice, bob;
  String aliceAuth, bobAuth, home;
  final HttpClient http =
      HttpClient.newBuilder()
          .sslContext(org.busystack.dav.testing.TestTls.instance().context())
          .followRedirects(HttpClient.Redirect.NEVER)
          .build();

  @BeforeEach
  void prepare() {

    String suffix=UUID.randomUUID().toString().substring(0,8);
    alice = accounts.provision("alice"+suffix, "Alice & Calendar", "a secure Alice password", false);
    bob = accounts.provision("bob"+suffix, "Bob Tasks", "a secure Bob password", false);
    aliceAuth =
        basic(
            "alice"+suffix,
            accounts.issueDavCredential(alice, "client", Instant.now().plusSeconds(3600)).secret());
    bobAuth =
        basic(
            "bob"+suffix,
            accounts.issueDavCredential(bob, "client", Instant.now().plusSeconds(3600)).secret());
    home = "/addressbooks/" + alice + "/";
  }

  private String basic(String user, String secret) {
    return "Basic "
        + Base64.getEncoder()
            .encodeToString((user + ":" + secret).getBytes(StandardCharsets.UTF_8));
  }

  private HttpRequest.Builder request(String path, String auth) {
    return HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + port + "/team/dav" + path))
        .header("Authorization", auth);
  }

  private HttpResponse<String> sendAs(
      String method, String path, String body, String auth, String... headers) throws Exception {
    var builder =
        request(path, auth)
            .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
    if (headers.length > 0) builder.headers(headers);
    return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }
  @Test
  void isolatedBooksPreserveOriginalVcardsAndRejectUidConflicts() throws Exception {
    String book=home+"people/";
    String member=book+"a.vcf";
    String namespaces=" xmlns:D='DAV:' xmlns:C='urn:ietf:params:xml:ns:carddav'>";
    String create="<D:mkcol"+namespaces+"<D:set><D:prop><D:resourcetype><D:collection/><C:addressbook/>"
        +"</D:resourcetype></D:prop></D:set></D:mkcol>";
    assertThat(sendAs("MKCOL",book,create,aliceAuth,"Content-Type","application/xml").statusCode()).isEqualTo(201);
    var original="BEGIN:VCARD\r\nVERSION:4.0\r\nUID:urn:uuid:"+UUID.randomUUID()+
        "\r\nFN:Åsa 雪\r\nitem1.EMAIL;TYPE=work:asa@example.org\r\nX-KEPT:one\r\n two\r\nEND:VCARD\r\n";
    var made=sendAs("PUT",member,original,aliceAuth,"If-None-Match","*","Content-Type","text/vcard");
    assertThat(made.statusCode()).isEqualTo(201);
    var tag=made.headers().firstValue("ETag").orElseThrow();
    assertThat(sendAs("GET",member,"",aliceAuth).body()).isEqualTo(original);
    assertThat(sendAs("GET",member,"",bobAuth).statusCode()).isEqualTo(404);
    assertThat(sendAs("PUT",book+"b.vcf",original,aliceAuth).body()).contains("no-uid-conflict");
    assertThat(sendAs("PUT",member,original.replace("urn:uuid:","urn:other:"),aliceAuth,"If-Match",tag).statusCode()).isEqualTo(403);
    assertThat(sendAs("PUT",member,original,aliceAuth,"If-Match","\"stale\"").statusCode()).isEqualTo(412);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM public.contact_changes c JOIN public.address_books b ON c.book_id=b.id WHERE b.owner_id=?",Integer.class,alice)).isOne();
    String query="<C:addressbook-query"+namespaces+"<D:prop><D:getetag/><C:address-data version='4.0'/></D:prop>"
        +"<C:filter><C:prop-filter name='FN'><C:text-match>a\u030asa</C:text-match></C:prop-filter></C:filter></C:addressbook-query>";
    var report=sendAs("REPORT",book,query,aliceAuth,"Depth","1");
    assertThat(report.statusCode()).isEqualTo(207);
    assertThat(report.body()).contains("a.vcf","Åsa","X-KEPT");
    assertThat(sendAs("DELETE",member,"",aliceAuth,"If-Match",tag).statusCode()).isEqualTo(204);
    assertThat(sendAs("GET",member,"",aliceAuth).statusCode()).isEqualTo(404);
    String other=original.replace("VERSION:4.0","VERSION:3.0\r\nN:Surname;Name;;;");
    assertThat(sendAs("PUT",member,other,aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("GET",member,"",aliceAuth).body()).isEqualTo(other);
  }
  private String contact(String id){
    return "BEGIN:VCARD\r\nVERSION:4.0\r\nUID:urn:uuid:"+id+"\r\nFN:Test\r\nEND:VCARD\r\n";
  }

  private void createBook(String book) throws Exception {
    var create="<D:mkcol xmlns:D='DAV:' xmlns:C='urn:ietf:params:xml:ns:carddav'>"
        +"<D:set><D:prop><D:resourcetype><D:collection/><C:addressbook/>"
        +"</D:resourcetype></D:prop></D:set></D:mkcol>";
    assertThat(sendAs("MKCOL",book,create,aliceAuth,"Content-Type","application/xml").statusCode()).isEqualTo(201);
  }

  @Test
  void transfersDoNotLoseTheSourceOrOverwriteADifferentUid() throws Exception {
    String a=home+"a/",b=home+"b/";
    createBook(a);createBook(b);
    String base="https://calendar.example/team/dav";
    String card=contact(UUID.randomUUID().toString());
    String different=contact(UUID.randomUUID().toString());
    assertThat(sendAs("PUT",a+"a.vcf",card,aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("PUT",b+"b.vcf",different,aliceAuth).statusCode()).isEqualTo(201);
    var rejected=sendAs("MOVE",a+"a.vcf","",aliceAuth,"Destination",base+b+"b.vcf");
    assertThat(rejected.statusCode()).isEqualTo(403);
    assertThat(rejected.body()).contains("no-uid-conflict",base+b+"b.vcf");
    assertThat(sendAs("GET",a+"a.vcf","",aliceAuth).body()).isEqualTo(card);
    assertThat(sendAs("GET",b+"b.vcf","",aliceAuth).body()).isEqualTo(different);
    assertThat(sendAs("COPY",a+"a.vcf","",aliceAuth,"Destination",base+a+"copy.vcf")
        .body()).contains("no-uid-conflict",base+a+"a.vcf");
    assertThat(sendAs("COPY",a+"a.vcf","",aliceAuth,"Destination",base+b+"copy.vcf")
        .statusCode()).isEqualTo(201);
    assertThat(sendAs("MOVE",a+"a.vcf","",aliceAuth,"Destination",base+b+"copy.vcf","Overwrite","F")
        .statusCode()).isEqualTo(412);
    assertThat(sendAs("MOVE",a+"a.vcf","",aliceAuth,"Destination",base+a+"renamed.vcf")
        .statusCode()).isEqualTo(201);
    assertThat(sendAs("GET",a+"a.vcf","",aliceAuth).statusCode()).isEqualTo(404);
    assertThat(sendAs("GET",a+"renamed.vcf","",aliceAuth).body()).isEqualTo(card);
  }

  private String page(String book,String token) throws Exception {
    var body="<sync-collection xmlns='DAV:'><sync-token>"+token+"</sync-token>"
        +"<sync-level>1</sync-level><limit><nresults>1</nresults></limit>"
        +"<prop><getetag/></prop></sync-collection>";
    var result=sendAs("REPORT",book,body,aliceAuth,"Depth","0");
    assertThat(result.statusCode()).isEqualTo(207);
    return result.body();
  }

  private String token(String body) {
    var xml=org.busystack.dav.protocol.DavXml.parse(body.getBytes(StandardCharsets.UTF_8));
    return org.busystack.dav.protocol.DavXml.required(xml,"DAV:","sync-token").getTextContent();
  }

  @Test
  void retryAfterConcurrentDeletionUsesTheOriginalSnapshot() throws Exception {
    var book=home+"paged/";
    createBook(book);
    for(String name:List.of("a","b","c"))
      assertThat(sendAs("PUT",book+name+".vcf",contact(UUID.randomUUID().toString()),aliceAuth)
          .statusCode()).isEqualTo(201);
    var first=page(book,"");
    assertThat(first).contains("a.vcf","507 Insufficient Storage","number-of-matches-within-limits").doesNotContain("b.vcf");
    assertThat(sendAs("DELETE",book+"b.vcf","",aliceAuth).statusCode()).isEqualTo(204);
    var second=page(book,token(first));
    assertThat(second).contains("b.vcf","200 OK","507 Insufficient Storage").doesNotContain("404 Not Found");
    assertThat(page(book,token(first))).isEqualTo(second);
    var last=page(book,token(second));
    assertThat(last).contains("c.vcf").doesNotContain("507 Insufficient Storage");
    assertThat(page(book,token(last))).contains("b.vcf","404 Not Found");
  }
  @Test
  void negotiatedRepresentationsAndOrderedPropertyChangesPreserveTheSource()throws Exception{
    String book=home+"negotiation/",member=book+"person.vcf";
    createBook(book);
    String original=contact(UUID.randomUUID().toString()).replace("FN:Test","FN:Test\\, Example\r\nN:Example;Test;;;");
    var created=sendAs("PUT",member,original,aliceAuth);
    var tag=created.headers().firstValue("ETag").orElseThrow();
    var v3=sendAs("GET",member,"",aliceAuth,"Accept","text/vcard;version=3.0");
    assertThat(v3.statusCode()).isEqualTo(200);
    assertThat(v3.body()).contains("VERSION:3.0");
    String otherTag=v3.headers().firstValue("ETag").orElseThrow();
    assertThat(otherTag).isNotEqualTo(tag);
    assertThat(sendAs("GET",member,"",aliceAuth,"If-None-Match",otherTag,"Accept","text/vcard;version=3.0")
        .statusCode()).isEqualTo(304);
    assertThat(sendAs("GET",member,"",aliceAuth,"Accept","application/json").statusCode()).isEqualTo(406);
    var patch="<propertyupdate xmlns='DAV:' xmlns:x='urn:notes' xml:lang='en'><set><prop>"
        +"<x:label>one<x:em/>two</x:label></prop></set></propertyupdate>";
    assertThat(sendAs("PROPPATCH",member,patch,aliceAuth).body()).contains("200 OK");
    assertThat(sendAs("PROPPATCH",member,patch.replace("one","bad").replace("</prop>","<getetag/></prop>"),
        aliceAuth).body()).contains("403 Forbidden","424 Failed Dependency");
    var prop=sendAs("PROPFIND",member,"",aliceAuth,"Depth","0");
    assertThat(prop.body()).contains("xml:lang","one","two").doesNotContain("bad<");
    assertThat(sendAs("GET",member,"",aliceAuth).body()).isEqualTo(original);
    assertThat(sendAs("GET",member,"",aliceAuth).headers().firstValue("ETag")).hasValue(tag);
  }

  @Test
  void expandsOnlyAuthorizedHrefsAndRestrictsPrincipalSearch() throws Exception {
    var expand="<expand-property xmlns='DAV:'><property name='current-user-principal'>"
        +"<property name='displayname'/><property name='principal-URL'><property name='resourcetype'/>"
        +"</property><property name='addressbook-home-set' namespace='urn:ietf:params:xml:ns:carddav'><property name='displayname'/></property></property><property name='absent' namespace='urn:test'/></expand-property>";
    var result=sendAs("REPORT","/",expand,aliceAuth);
    assertThat(result.statusCode()).isEqualTo(207);
    assertThat(result.body()).contains("/team/dav/principals/"+alice+"/","Alice &amp; Calendar",
        "404 Not Found","principal-URL","resourcetype","Contacts").doesNotContain("Bob Tasks",bob.toString());
    assertThat(sendAs("REPORT","/",expand.replace("displayname","bad:name"),aliceAuth)
        .statusCode()).isEqualTo(400);
    var find="<principal-property-search xmlns='DAV:'><property-search><prop><displayname/>"
        +"</prop><match>a</match></property-search><prop><displayname/></prop>"
        +"<apply-to-principal-collection-set/></principal-property-search>";
    var matches=sendAs("REPORT","/",find,aliceAuth,"Depth","0");
    assertThat(matches.statusCode()).isEqualTo(207);
    assertThat(matches.body()).contains("Alice &amp; Calendar").doesNotContain("Bob Tasks");
    assertThat(sendAs("REPORT","/",find,aliceAuth,"Depth","1").statusCode()).isEqualTo(400);
    var hidden=HttpRequest.newBuilder(URI.create("https://127.0.0.1:"+port+"/team/dav/principals/"+bob+"/"))
        .header("Authorization",aliceAuth).header("Depth","0")
        .method("PROPFIND",HttpRequest.BodyPublishers.noBody()).build();
    assertThat(http.send(hidden,HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(404);
  }

  @Test
  void grantsAreAtomicAndRevocationFencesAccessAndContinuations()throws Exception{
    String book=home+"shared/";
    String mk="<mkcol xmlns='DAV:'><set><prop><resourcetype><collection/>"
        +"<addressbook xmlns='urn:ietf:params:xml:ns:carddav'/></resourcetype></prop></set></mkcol>";
    assertThat(sendAs("MKCOL",book,mk,aliceAuth,"Content-Type","application/xml").statusCode()).isEqualTo(201);
    String card="BEGIN:VCARD\r\nVERSION:4.0\r\nUID;VALUE=text:one\r\nFN:Alice\r\nEND:VCARD\r\n";
    String file=book+"a.vcf";
    assertThat(sendAs("PUT",file,card,aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("PUT",book+"b.vcf",card.replace("one","two"),aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("GET",file,"",bobAuth).statusCode()).isEqualTo(404);
    String read="<acl xmlns='DAV:'><ace><principal><href>/team/dav/principals/"+bob
        +"/</href></principal><grant><privilege><read/></privilege></grant></ace></acl>";
    assertThat(sendAs("ACL",book,read,aliceAuth).statusCode()).isEqualTo(200);
    assertThat(sendAs("GET",file,"",bobAuth).body()).isEqualTo(card);
    assertThat(sendAs("DELETE",file,"",bobAuth).body()).contains("need-privileges");
    assertThat(sendAs("ACL",book,read,bobAuth).statusCode()).isEqualTo(403);
    var selector="<propfind xmlns='DAV:'><prop><acl/><owner/><current-user-principal/>"
        +"<current-user-privilege-set/></prop></propfind>";
    assertThat(sendAs("PROPFIND",file,selector,bobAuth,"Depth","0").body())
        .contains("inherited",alice.toString(),bob.toString()).doesNotContain("write-content");
    String byOwner="<principal-match xmlns='DAV:'><principal-property><owner/></principal-property>"
        +"<prop><displayname/><getetag/></prop></principal-match>";
    var own=sendAs("REPORT",book,byOwner,aliceAuth,"Depth","0");
    assertThat(own.statusCode()).isEqualTo(207);
    assertThat(own.body()).contains("a.vcf","b.vcf","getetag").doesNotContain("address-data");
    assertThat(sendAs("REPORT",book,byOwner,bobAuth).body()).doesNotContain("a.vcf","b.vcf");
    assertThat(sendAs("REPORT",book,byOwner.replace("<owner/>","<current-user-principal/>"),bobAuth)
        .body()).contains("a.vcf","b.vcf");
    assertThat(sendAs("REPORT",book,byOwner,aliceAuth,"Depth","1").statusCode()).isEqualTo(400);
    assertThat(sendAs("REPORT",file,byOwner,aliceAuth).body()).contains("supported-report");
    String unchanged=token(page(book,""));
    assertThat(sendAs("ACL",book,read.replace("grant","deny"),aliceAuth).body()).contains("grant-only");
    assertThat(token(page(book,""))).isEqualTo(unchanged);
    assertThat(sendAs("GET",file,"",bobAuth).statusCode()).isEqualTo(200);
    var group=UUID.randomUUID();
    jdbc.update("INSERT INTO public.sharing_groups(id,name,created_by) VALUES (?,?,?)",group,"Team-"+group,alice);
    jdbc.update("INSERT INTO public.sharing_group_members(group_id,account_id) VALUES (?,?)",group,bob);
    var write=read.replace(bob.toString(),group.toString()).replace("</grant>","<privilege><write/></privilege></grant>");
    assertThat(sendAs("ACL",book,write,aliceAuth).statusCode()).isEqualTo(200);
    assertThat(sendAs("PUT",file,card.replace("Alice","Changed"),bobAuth).statusCode()).isEqualTo(204);
    assertThat(sendAs("GET",file,"",aliceAuth).body()).contains("Changed");
    assertThat(sendAs("DELETE",book,"",bobAuth).statusCode()).isEqualTo(403);
    var first="<sync-collection xmlns='DAV:'><sync-token></sync-token><sync-level>1</sync-level>"
        +"<limit><nresults>1</nresults></limit><prop><getetag/></prop></sync-collection>";
    var cursor=token(sendAs("REPORT",book,first,bobAuth).body());
    var continuation=first.replace("</sync-token>",cursor+"</sync-token>");
    jdbc.update("DELETE FROM public.sharing_group_members WHERE group_id=?",group);
    assertThat(sendAs("REPORT",book,continuation,bobAuth).statusCode()).isEqualTo(404);
    assertThat(sendAs("REPORT",book,byOwner,bobAuth).statusCode()).isEqualTo(404);
    assertThat(sendAs("GET",file,"",bobAuth).statusCode()).isEqualTo(404);
    jdbc.update("INSERT INTO public.sharing_group_members(group_id,account_id) VALUES (?,?)",group,bob);
    assertThat(sendAs("REPORT",book,continuation,bobAuth).body()).contains("valid-sync-token");
    assertThat(sendAs("ACL",book,"<acl xmlns='DAV:'/>",aliceAuth).statusCode()).isEqualTo(200);
    assertThat(sendAs("GET",file,"",bobAuth).statusCode()).isEqualTo(404);
  }

  @Test
  void extendedCollectionCreationCommitsAllPropertiesOrNone() throws Exception {
    String path=home+"ordered/";
    String create="<mkcol xmlns='DAV:' xmlns:p='urn:example'><set><prop><resourcetype><collection/>"
        +"<addressbook xmlns='urn:ietf:params:xml:ns:carddav'/></resourcetype>"
        +"<displayname>First</displayname></prop></set><set><prop><displayname>Second</displayname>"
        +"<p:note>Keep me</p:note></prop></set></mkcol>";
    var rejected=sendAs("MKCOL",path,create.replace("<p:note>","<getetag/><p:note>"),
        aliceAuth,"Content-Type","application/xml");
    assertThat(rejected.statusCode()).isEqualTo(403);
    assertThat(rejected.body()).contains("mkcol-response","424 Failed Dependency","cannot-modify-protected-property");
    assertThat(sendAs("PROPFIND",path,"",aliceAuth,"Depth","0").statusCode()).isEqualTo(404);
    assertThat(sendAs("MKCOL",path,create,aliceAuth,"Content-Type","application/xml").statusCode()).isEqualTo(201);
    assertThat(sendAs("PROPFIND",path,"",aliceAuth,"Depth","0").body())
        .contains("Second","Keep me").doesNotContain("First");
    assertThat(sendAs("OPTIONS",path,"",aliceAuth).headers().firstValue("DAV").orElseThrow())
        .contains("extended-mkcol");
  }

  @Test
  void groupedFiltersProjectionAndExtendedVcardFieldsKeepTheWholeObjectValidator() throws Exception {
    String book=home+"families/", member=book+"extended.vcf";
    createBook(book);
    String raw=contact(UUID.randomUUID().toString()).replace("FN:Test",
        "FN:Åsa Ångström\r\nN;JSCOMPS=\";1;0\":Ångström;Åsa;;;;;\r\n"
        +"ADR:;;54321 Oak St;Reston;;;;;;;Oak St;54321;;;;;;\r\n"
        +"PRONOUNS;LANGUAGE=en:she/her\r\n"
        +"item1.EMAIL;TYPE=work,x-office:work@example.org\r\n"
        +"item2.EMAIL;TYPE=home:personal@example.org\r\n"
        +"item1.X-EXTRA;X-LABEL=\"A^^B^'C^nD^x^N\":Snow\r\n 雪\r\n"
        +"PHOTO:data:image/png;base64,iVBORw0KGgo=");
    var created=sendAs("PUT",member,raw,aliceAuth,"Content-Type","text/vcard;version=4.0");
    assertThat(created.statusCode()).isEqualTo(201);
    var etag=created.headers().firstValue("ETag").orElseThrow();
    String ns=" xmlns:D='DAV:' xmlns:C='urn:ietf:params:xml:ns:carddav'>";
    String props="<D:prop><D:getetag/><C:address-data version='4.0'>"
        +"<C:prop name='ITEM2.email'/><C:prop name='item1.X-EXTRA' novalue='yes'/>"
        +"<C:prop name='N'/><C:prop name='ADR'/><C:prop name='PRONOUNS'/></C:address-data></D:prop>";
    String query="<C:addressbook-query"+ns+props+"<C:filter test='allof'>"
        +"<C:prop-filter name='item1.email' test='allof'>"
        +"<C:text-match match-type='starts-with'>Work@</C:text-match>"
        +"<C:text-match match-type='ends-with'>.org</C:text-match>"
        +"<C:param-filter name='type'><C:text-match match-type='equals'>WORK</C:text-match></C:param-filter>"
        +"</C:prop-filter><C:prop-filter name='X-EXTRA' test='allof'>"
        +"<C:text-match>ow雪</C:text-match><C:param-filter name='X-LABEL'>"
        +"<C:text-match match-type='equals'>A^B&quot;C&#10;D^x^N</C:text-match></C:param-filter>"
        +"</C:prop-filter><C:prop-filter name='FN'><C:text-match>a\u030asa</C:text-match></C:prop-filter>"
        +"<C:prop-filter name='EMAIL'><C:text-match negate-condition='yes'>.com</C:text-match></C:prop-filter>"
        +"</C:filter></C:addressbook-query>";
    var report=sendAs("REPORT",book,query,aliceAuth,"Depth","1");
    assertThat(report.statusCode()).isEqualTo(207);
    assertThat(report.body()).contains("extended.vcf",etag.substring(1,etag.length()-1),
        "personal@example.org","item1.X-EXTRA","JSCOMPS","Oak St;54321","she/her")
        .doesNotContain("work@example.org","Snow","PHOTO:");
    assertThat(sendAs("REPORT",book,query.replace("item1.email","item2.email"),aliceAuth,"Depth","1").body())
        .doesNotContain("extended.vcf");
    assertThat(sendAs("REPORT",book,query.replace("<C:text-match>a","<C:text-match collation='i;ascii-casemap'>a"),
        aliceAuth,"Depth","1").body()).doesNotContain("extended.vcf");
    assertThat(sendAs("REPORT",member,query,aliceAuth,"Depth","0").body()).contains("extended.vcf");
    assertThat(sendAs("REPORT",member,query.replace("<C:text-match>a","<C:text-match collation='default'>a"),
        aliceAuth,"Depth","0").body()).contains("extended.vcf");
    assertThat(sendAs("REPORT",member,query.replace("<C:text-match>a","<C:text-match collation='i;*'>a"),
        aliceAuth,"Depth","0").body()).contains("supported-collation");
    for (String collation:List.of("","ı;ascii-casemap")) {
      var invalid=sendAs("REPORT",member,query.replace("<C:text-match>a","<C:text-match collation='"+collation+"'>a"),
          aliceAuth,"Depth","0");
      assertThat(invalid.statusCode()).isEqualTo(403);
      assertThat(invalid.body()).contains("supported-collation");
    }
    assertThat(sendAs("REPORT",book,query,aliceAuth,"Depth","0").body()).doesNotContain("extended.vcf");
    assertThat(sendAs("REPORT",book,query,aliceAuth).statusCode()).isEqualTo(400);
    String multi="<C:addressbook-multiget"+ns+props+"<D:href>/team/dav"+member+"</D:href>"
        +"<D:href>/team/dav"+book+"absent.vcf</D:href></C:addressbook-multiget>";
    assertThat(sendAs("REPORT",book,multi,aliceAuth,"Depth","1").statusCode()).isEqualTo(400);
    assertThat(sendAs("REPORT",book,multi,aliceAuth,"Depth","0").body())
        .contains("personal@example.org","absent.vcf","404 Not Found").doesNotContain("work@example.org");
    var mixed=sendAs("REPORT",book,multi.replace("/team/dav"+book+"absent.vcf",
        "https://other.invalid/team/dav/outside.vcf"),aliceAuth,"Depth","0");
    assertThat(mixed.statusCode()).isEqualTo(207);
    assertThat(mixed.body()).contains("personal@example.org","outside.vcf","404 Not Found");
    assertThat(sendAs("GET",member,"",aliceAuth).body()).isEqualTo(raw);
  }

  @Test
  void reportDiscoveryPreconditionsAndLimitedQueriesOnBooksAndMembers() throws Exception {
    String book=home+"reporting/", member=book+"a.vcf";
    createBook(book);
    for (String name : List.of("a","b"))
      assertThat(sendAs("PUT",book+name+".vcf",contact(UUID.randomUUID().toString()),aliceAuth).statusCode())
          .isEqualTo(201);
    String ns=" xmlns:D='DAV:' xmlns:C='urn:ietf:params:xml:ns:carddav'>";
    String names="<D:propfind"+ns+"<D:prop><D:supported-report-set/><C:supported-collation-set/><C:address-data/></D:prop></D:propfind>";
    for (String resource : List.of(book,member)) {
      assertThat(sendAs("PROPFIND",resource,names,aliceAuth,"Depth","0").body())
          .contains("addressbook-multiget","addressbook-query","expand-property","404 Not Found",
              "i;ascii-casemap","i;unicode-casemap");
      var protectedSet="<D:propertyupdate"+ns+"<D:remove><D:prop><C:supported-collation-set/>"
          +"</D:prop></D:remove></D:propertyupdate>";
      assertThat(sendAs("PROPPATCH",resource,protectedSet,aliceAuth).body()).contains("cannot-modify-protected-property");
      assertThat(sendAs("PROPFIND",resource,"",aliceAuth,"Depth","0").body())
          .doesNotContain("supported-report-set","address-data","supported-collation-set","max-resource-size");
    }
    String query="<C:addressbook-query"+ns+"<D:prop><D:getetag/></D:prop><C:filter/>"
        +"<C:limit><C:nresults>1</C:nresults></C:limit></C:addressbook-query>";
    var namesOnly=sendAs("REPORT",member,query.replace("<D:prop><D:getetag/></D:prop>","<D:propname/>"),
        aliceAuth,"Depth","0");
    assertThat(namesOnly.statusCode()).isEqualTo(207);
    assertThat(namesOnly.body()).contains("supported-collation-set").doesNotContain("address-data");
    for (String target:List.of(book,member)) {
      var zero=sendAs("REPORT",target,query.replace(">1<",">0<"),aliceAuth,
          "Depth",target.equals(book)?"1":"0");
      assertThat(zero.statusCode()).isEqualTo(207);
      var multi=org.busystack.dav.protocol.DavXml.parse(zero.body().getBytes(StandardCharsets.UTF_8));
      var failure=single(multi,"response");
      assertThat(single(failure,"href").getTextContent()).isEqualTo("https://calendar.example/team/dav"+target);
      assertThat(single(failure,"status").getTextContent()).isEqualTo("HTTP/1.1 507 Insufficient Storage");
      single(single(failure,"error"),"number-of-matches-within-limits");
      assertThat(zero.body()).doesNotContain("getetag");
    }
    assertThat(sendAs("REPORT",book,query,aliceAuth,"Depth","infinity").body())
        .contains("a.vcf","507 Insufficient Storage","number-of-matches-within-limits").doesNotContain("b.vcf");
    assertThat(sendAs("REPORT",book,query.replace("<D:getetag/>","<C:address-data version='9.0'/>"),
        aliceAuth,"Depth","0").body()).contains("supported-address-data");
    assertThat(sendAs("REPORT",book,query.replace("<C:filter/>","<C:filter><C:prop-filter name='X-UNUSED'>"
        +"<C:text-match collation='invalid'>text</C:text-match></C:prop-filter></C:filter>"),
        aliceAuth,"Depth","1").body()).contains("supported-collation");
  }

  @Test
  void collectionTransfersRespectDepthNamespacePropertiesAndGrantBoundaries() throws Exception {
    String source=home+"source/", target=home+"target/", renamed=home+"renamed/";
    String base="https://calendar.example/team/dav";
    createBook(source);
    var bytes=contact(UUID.randomUUID().toString());
    assertThat(sendAs("PUT",source+"a.vcf",bytes,aliceAuth).statusCode()).isEqualTo(201);
    var patch="<propertyupdate xmlns='DAV:'><set><prop><detail xmlns='urn:test'>kept</detail>"
        +"</prop></set></propertyupdate>";
    for (String path : List.of(source,source+"a.vcf"))
      assertThat(sendAs("PROPPATCH",path,patch,aliceAuth).body()).contains("200 OK");
    String acl="<acl xmlns='DAV:'><ace><principal><href>/team/dav/principals/"+bob
        +"/</href></principal><grant><privilege><read/></privilege></grant></ace></acl>";
    assertThat(sendAs("ACL",source,acl,aliceAuth).statusCode()).isEqualTo(200);
    String originalToken=token(page(source,""));
    assertThat(sendAs("COPY",source,"",aliceAuth,"Destination",base+source+"inside/")
        .body()).contains("addressbook-collection-location-ok");
    assertThat(sendAs("COPY",source,"",aliceAuth,"Destination",base+target,"Depth","0")
        .statusCode()).isEqualTo(201);
    assertThat(sendAs("PROPFIND",target,"",aliceAuth,"Depth","1").body()).contains("kept").doesNotContain("a.vcf");
    assertThat(sendAs("COPY",source,"",aliceAuth,"Destination",base+target,"Overwrite","F")
        .statusCode()).isEqualTo(412);
    assertThat(sendAs("COPY",source,"",aliceAuth,"Destination",base+target).statusCode()).isEqualTo(204);
    assertThat(sendAs("GET",target+"a.vcf","",aliceAuth).body()).isEqualTo(bytes);
    assertThat(sendAs("PROPFIND",target+"a.vcf","",aliceAuth,"Depth","0").body()).contains("kept");
    assertThat(sendAs("GET",target+"a.vcf","",bobAuth).statusCode()).isEqualTo(404);
    var snapshot=page(target,"");
    assertThat(snapshot).contains("a.vcf");
    assertThat(token(snapshot)).isNotEqualTo(originalToken);
    assertThat(sendAs("MOVE",source,"",aliceAuth,"Destination",base+renamed,"Depth","0")
        .statusCode()).isEqualTo(400);
    assertThat(sendAs("MOVE",source,"",aliceAuth,"Destination",base+renamed).statusCode()).isEqualTo(201);
    assertThat(sendAs("GET",source+"a.vcf","",aliceAuth).statusCode()).isEqualTo(404);
    assertThat(sendAs("GET",renamed+"a.vcf","",bobAuth).body()).isEqualTo(bytes);
    assertThat(token(page(renamed,""))).isEqualTo(originalToken);
    assertThat(sendAs("DELETE",renamed,"",aliceAuth).statusCode()).isEqualTo(204);
    assertThat(sendAs("GET",target+"a.vcf","",aliceAuth).body()).isEqualTo(bytes);
  }

  @Test
  void concurrentUidAndValidatorWritersCommitOnceAndRejectionsPreserveTheSnapshot() throws Exception {
    String book=home+"writers/";
    createBook(book);
    String value=contact(UUID.randomUUID().toString());
    try (var executor=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      var first=executor.submit(()->sendAs("PUT",book+"a",value,aliceAuth));
      var second=executor.submit(()->sendAs("PUT",book+"b",value,aliceAuth));
      var results=List.of(first.get(),second.get());
      assertThat(List.of(first.get().statusCode(),second.get().statusCode())).containsExactlyInAnyOrder(201,403);
      assertThat(results.stream().filter(r->r.statusCode()==403).findFirst().orElseThrow().body())
          .contains("no-uid-conflict");
      String member=book+(results.getFirst().statusCode()==201?"a":"b");
      var tag=sendAs("GET",member,"",aliceAuth).headers().firstValue("ETag").orElseThrow();
      var edit=executor.submit(()->sendAs("PUT",member,value.replace("Test","A"),aliceAuth,"If-Match",tag));
      var competing=executor.submit(()->sendAs("PUT",member,value.replace("Test","B"),aliceAuth,"If-Match",tag));
      assertThat(List.of(edit.get().statusCode(),competing.get().statusCode())).containsExactlyInAnyOrder(204,412);
      var winner=sendAs("GET",member,"",aliceAuth);
      assertThat(winner.body()).isIn(value.replace("Test","A"),value.replace("Test","B"));
      String before=page(book,"");
      var excessive=sendAs("PUT",member,"x".repeat(1048577),aliceAuth);
      assertThat(excessive.statusCode()).isEqualTo(403);
      assertThat(excessive.body()).contains("max-resource-size");
      assertThat(sendAs("PUT",member,value+value,aliceAuth).body()).contains("valid-address-data");
      assertThat(sendAs("PUT",member,value,aliceAuth,"Content-Type","text/plain").body())
          .contains("supported-address-data");
      assertThat(page(book,"")).isEqualTo(before);
      assertThat(sendAs("GET",member,"",aliceAuth).body()).isEqualTo(winner.body());
      assertThat(jdbc.queryForObject("""
          SELECT count(*) FROM public.contact_changes c JOIN public.address_books b ON b.id=c.book_id
          WHERE b.owner_id=?
          """,Integer.class,alice)).isEqualTo(2);
      assertThat(jdbc.queryForObject("""
          SELECT v.value FROM public.contact_values v JOIN public.address_objects o ON v.card_id=o.id
          JOIN public.address_books b ON o.book_id=b.id WHERE b.owner_id=? AND v.property='FN'
          """,String.class,alice)).isEqualTo(edit.get().statusCode()==204?"A":"B");
    }
  }

  @Test
  void failedConversionsStayLocalToOneResponseAndKeepTheSourceIntact() throws Exception {
    String book=home+"representations/", group=book+"group.vcf", person=book+"person.vcf";
    createBook(book);
    String card=contact(UUID.randomUUID().toString()).replace("FN:Test",
        "KIND:group\r\nFN:Working Group\r\nMEMBER:urn:uuid:"+UUID.randomUUID());
    var created=sendAs("PUT",group,card,aliceAuth,"Content-Type","text/vcard;version=\"4.0\"");
    assertThat(created.statusCode()).isEqualTo(201);
    var tag=created.headers().firstValue("ETag").orElseThrow();
    assertThat(sendAs("PUT",person,contact(UUID.randomUUID().toString()),aliceAuth).statusCode()).isEqualTo(201);
    String watermark=token(page(book,token(page(book,""))));
    var conversion=sendAs("GET",group,"",aliceAuth,"Accept","text/vcard;version=3.0");
    assertThat(conversion.statusCode()).isEqualTo(415);
    assertThat(conversion.body()).contains("supported-address-data-conversion").doesNotContain("Working Group");
    String request="<c:addressbook-multiget xmlns='DAV:' xmlns:c='urn:ietf:params:xml:ns:carddav'>"
        +"<prop><getetag/><c:address-data version='3.0'/></prop><href>/team/dav"+group+"</href>"
        +"<href>/team/dav"+person+"</href></c:addressbook-multiget>";
    var response=sendAs("REPORT",book,request,aliceAuth,"Depth","0");
    assertThat(response.statusCode()).isEqualTo(207);
    var xml=org.busystack.dav.protocol.DavXml.parse(response.body().getBytes(StandardCharsets.UTF_8));
    var members=org.busystack.dav.protocol.DavXml.children(xml,"DAV:","response");
    assertThat(members).hasSize(2);
    assertThat(members.getFirst().getTextContent()).contains("group.vcf","415 Unsupported Media Type")
        .doesNotContain("200 OK","Working Group");
    assertThat(members.getFirst().getElementsByTagNameNS(Contact.NS,"supported-address-data-conversion")
        .getLength()).isEqualTo(1);
    assertThat(members.getLast().getTextContent()).contains("person.vcf","200 OK","VERSION:3.0");
    var preserved=sendAs("GET",group,"",aliceAuth);
    assertThat(preserved.body()).isEqualTo(card);
    assertThat(preserved.headers().firstValue("ETag")).contains(tag);
    assertThat(token(page(book,watermark))).isEqualTo(watermark);
  }

  @Test
  void mediaParametersAndCardinalityAreCheckedBeforeUpdatingTheVersion() throws Exception {
    String book=home+"admission/", person=book+"person.vcf";
    createBook(book);
    String card=contact(UUID.randomUUID().toString()).replace("FN:Test",
        "FN:Jane\r\nN;ALTID=1;LANGUAGE=en:Doe;Jane;;;\r\nN;ALTID=1;LANGUAGE=fr:Doe;Jeanne;;;");
    var created=sendAs("PUT",person,card,aliceAuth,"Content-Type","text/vcard;version=4.0;charset=UTF-8");
    assertThat(created.statusCode()).isEqualTo(201);
    String watermark=token(page(book,""));
    for(String type:List.of("text/vcard;version=3.0","text/vcard;charset=iso-8859-1")) {
      var response=sendAs("PUT",person,card,aliceAuth,"Content-Type",type);
      assertThat(response.statusCode()).isEqualTo(403);
      assertThat(response.body()).contains("supported-address-data");
    }
    for(String bad:List.of(card.replace("ALTID=1;LANGUAGE=fr","ALTID=2;LANGUAGE=fr"),
        card.replace("Jane;;;","Jane;"),card.replace("FN:Jane","FN:Jane\r\nMEMBER:urn:uuid:"+UUID.randomUUID()),
        card.replace("FN:Jane","FN:Jane\r\nEMAIL;TYPE:a@example.org"),
        card.replace("FN:Jane","FN:Jane\r\nGEO:geo:90.00000000000000001\\,0"),
        card.replace("FN:Jane","FN:Jane\r\nADR;GEO=\"geo:08,0003;crs=wgs84\":;;Road;;;;"),
        card.replace("FN:Jane","FN:Jane\r\nX-N;VALUE=integer:1,2"),
        card.replace("FN:Jane","FN:Jane\r\nLANG:de-1901-1901"),
        "group1."+card,card.stripTrailing(),card.replace("\r\n","\n"))) {
      var response=sendAs("PUT",person,bad,aliceAuth);
      assertThat(response.statusCode()).isEqualTo(403);
      assertThat(response.body()).contains("valid-address-data");
    }
    String classic=card.replace("VERSION:4.0","VERSION:3.0\r\nSOURCE;CONTEXT=LDAP:https://example.com/")
        .replace("N;ALTID=1;LANGUAGE=en:","N:").replace("N;ALTID=1;LANGUAGE=fr:Doe;Jeanne;;;\r\n","");
    for (String bad:List.of(classic,classic.replace("SOURCE;CONTEXT=LDAP:https://example.com/",
        "IMPP;VALUE=uri:im:alice@example.org"))) {
      var mismatch=sendAs("PUT",person,bad,aliceAuth,"Content-Type","text/vcard;version=3.0");
      assertThat(mismatch.statusCode()).isEqualTo(403);
      assertThat(mismatch.body()).contains("valid-address-data");
    }
    var preserved=sendAs("GET",person,"",aliceAuth);
    assertThat(preserved.body()).isEqualTo(card);
    assertThat(preserved.headers().firstValue("ETag")).isEqualTo(created.headers().firstValue("ETag"));
    assertThat(token(page(book,watermark))).isEqualTo(watermark);
  }

  @Test
  void sourceIdentifiersAndPreferencesAreValidatedAcrossTheEntireCard() throws Exception {
    String book=home+"sources/", person=book+"person.vcf";
    createBook(book);
    String raw=contact(UUID.randomUUID().toString()).replace("FN:Test",
        "FN:Test\r\nN;SORT-AS=\"Doe\",\"Jane\":Doe;Jane;;;\r\n"
        +"EMAIL;PREF=1;PID=3.01,4.2:one@example.org\r\nEMAIL;PREF=100;PID=5:two@example.org\r\n"
        +"CLIENTPIDMAP:2;urn:uuid:"+UUID.randomUUID()+"\r\nCLIENTPIDMAP:1;urn:uuid:"+UUID.randomUUID());
    var made=sendAs("PUT",person,raw,aliceAuth);
    assertThat(made.statusCode()).isEqualTo(201);
    String token=token(page(book,""));
    for(String bad:List.of(raw.replace("PREF=1;","PREF=0;"),raw.replace("PREF=100","PREF=101"),
        raw.replace("3.01","0.01"),raw.replace("4.2","4.0"),raw.replace("4.2","4.2.1"),
        raw.replace("MAP:2","MAP:3"),raw.replace("MAP:1","MAP:0"),raw.replace("MAP:2;urn:uuid:","MAP:2;relative/"),
        raw.replace("PID=5","PID="),raw.replace("UID:","UID;PID=1:"),
        raw.replace("CLIENTPIDMAP:2","CLIENTPIDMAP;PID=2:2"),
        raw.replace("N;SORT-AS=","N;SORT-AS=a,b,c,d,"))) {
      var rejected=sendAs("PUT",person,bad,aliceAuth);
      assertThat(rejected.statusCode()).isEqualTo(403);
      assertThat(rejected.body()).contains("valid-address-data");
    }
    var original=sendAs("GET",person,"",aliceAuth);
    assertThat(original.body()).isEqualTo(raw);
    assertThat(original.headers().firstValue("ETag")).isEqualTo(made.headers().firstValue("ETag"));
    assertThat(token(page(book,token))).isEqualTo(token);
  }

  @Test
  void conversionMetadataSurvivesFoldingProjectionAndRejectedReplacement() throws Exception {
    String book=home+"conversion-data/", person=book+"person.vcf";
    createBook(book);
    String raw=contact(UUID.randomUUID().toString()).replace("FN:Test",
        "FN:John Doe\r\nN;JSCOMPS=\";1;2;2,1;0;6;4,1\":Doe;John;P.,Q.;;Jr.,M.D.;;Jr.\r\n"
        +"ADR;JSCOMPS=\"s,\\, ;11;s, ;10;3\":;;54321 Oak St;Reston;;;;;;;Oak St;54321;;;;;;\r\n"
        +"JSPROP;JSPTR=\"example.org:extra~1field\":{\"label\":\"two words\"\\,\r\n \"active\":true}");
    var created=sendAs("PUT",person,raw,aliceAuth);
    assertThat(created.statusCode()).isEqualTo(201);
    String watermark=token(page(book,""));
    String query="<C:addressbook-query xmlns:D='DAV:' xmlns:C='urn:ietf:params:xml:ns:carddav'>"
        +"<D:prop><D:getetag/><C:address-data version='4.0'><C:prop name='JSPROP'/></C:address-data></D:prop>"
        +"<C:filter><C:prop-filter name='JSPROP'><C:param-filter name='JSPTR'>"
        +"<C:text-match match-type='equals'>example.org:extra~1field</C:text-match>"
        +"</C:param-filter></C:prop-filter></C:filter></C:addressbook-query>";
    assertThat(sendAs("REPORT",book,query,aliceAuth,"Depth","1").body())
        .contains("person.vcf","JSPROP;JSPTR","two words","active").doesNotContain("JSCOMPS");
    assertThat(sendAs("GET",person,"",aliceAuth,"Accept","text/vcard;version=3.0").body())
        .contains("supported-address-data-conversion");
    for(String bad:List.of(raw.replace("2,1;0","2,0;0"),raw.replace("2,1;0","2,2;0"),
        raw.replace("2,1;0","2,1"),raw.replace("11;s, ","19;s, "),
        raw.replace("JSPTR","X-MISSING"),raw.replace("~1field","~2field"),
        raw.replace("JSPTR=\"example.org:extra~1field\"","JSPTR=unquoted"),
        raw.replace("true}","true }"),raw.replace("true}","true"),raw.replace("true}","true}{}"))) {
      var response=sendAs("PUT",person,bad,aliceAuth);
      assertThat(response.statusCode()).isEqualTo(403);
      assertThat(response.body()).contains("valid-address-data");
    }
    var original=sendAs("GET",person,"",aliceAuth);
    assertThat(original.body()).isEqualTo(raw);
    assertThat(original.headers().firstValue("ETag")).isEqualTo(created.headers().firstValue("ETag"));
    assertThat(token(page(book,watermark))).isEqualTo(watermark);
  }

  @Test
  void collectionMetadataAndDiscoverySurviveCopiesAndRenames() throws Exception {
    String book=home+"directory/", copy=home+"directory-copy/", renamed=home+"directory-renamed/";
    String base="https://calendar.example/team/dav";
    String ns=" xmlns='DAV:' xmlns:c='urn:ietf:params:xml:ns:carddav'>";
    String description="<c:addressbook-description xml:lang='fr'>Équipe &amp; amis</c:addressbook-description>";
    String create="<mkcol"+ns+"<set><prop><resourcetype><collection/><c:addressbook/></resourcetype>"
        +description+"</prop></set></mkcol>";
    assertThat(sendAs("MKCOL",book,create,aliceAuth,"Content-Type","application/xml").statusCode()).isEqualTo(201);
    assertThat(sendAs("MKCOL",book+"nested/",create,aliceAuth,"Content-Type","application/xml")
        .body()).contains("addressbook-collection-location-ok");
    String propfind="<propfind"+ns+"<prop><resourcetype/><c:addressbook-description/>"
        +"<c:supported-address-data/><c:max-resource-size/><c:supported-collation-set/></prop></propfind>";
    for(String property:List.of("supported-address-data","max-resource-size","supported-collation-set")){
      var patch="<propertyupdate"+ns+"<set><prop><c:addressbook-description>Invalid</c:addressbook-description>"
          +"</prop></set><remove><prop><c:"+property+"/></prop></remove></propertyupdate>";
      assertThat(sendAs("PROPPATCH",book,patch,aliceAuth).body())
          .contains("403 Forbidden","424 Failed Dependency","cannot-modify-protected-property");
    }
    assertThat(sendAs("COPY",book,"",aliceAuth,"Destination",base+copy).statusCode()).isEqualTo(201);
    assertThat(sendAs("MOVE",copy,"",aliceAuth,"Destination",base+renamed).statusCode()).isEqualTo(201);
    for(String path:List.of(book,renamed)){
      var result=sendAs("PROPFIND",path,propfind,aliceAuth,"Depth","0");
      assertThat(result.statusCode()).isEqualTo(207);
      assertThat(result.body()).contains("Équipe &amp; amis","text/vcard","3.0","4.0","1048576",
          "i;ascii-casemap","i;unicode-casemap").doesNotContain("Invalid","404 Not Found");
      assertThat(sendAs("PROPFIND",path,"",aliceAuth,"Depth","0").body())
          .doesNotContain("addressbook-description","supported-address-data","supported-collation-set","max-resource-size");
      var response=sendAs("OPTIONS",path,"",aliceAuth);
      assertThat(response.headers().firstValue("DAV").orElseThrow()).contains("addressbook","extended-mkcol");
      assertThat(response.headers().firstValue("Allow").orElseThrow()).contains("REPORT").doesNotContain("LOCK");
    }
  }

  @Test
  void mkcolConditionsUseLockedStateIncludingOtherBooks() throws Exception {
    String create="<mkcol xmlns='DAV:'><set><prop><resourcetype><collection/>"
        +"<addressbook xmlns='urn:ietf:params:xml:ns:carddav'/></resourcetype></prop></set></mkcol>";
    String book=home+"create/", tag="<https://calendar.example/team/dav"+book+"> ";
    String absent="(<urn:example:none>)";
    for (var condition:List.of(absent,tag+absent,"([\"unused\"])")) {
      var reply=sendAs("MKCOL",book,create,aliceAuth,"Content-Type","application/xml","If",condition);
      assertThat(reply.statusCode()).isEqualTo(412);
    }
    assertThat(sendAs("MKCOL",book,create,aliceAuth,"Content-Type","application/xml","If","()")
        .statusCode()).isEqualTo(400);
    assertThat(sendAs("MKCOL",book,create,aliceAuth,"Content-Type","application/xml","If-Match","*")
        .statusCode()).isEqualTo(412);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM public.address_books WHERE owner_id=?",
        Integer.class,alice)).isZero();
    String negate="(Not <urn:example:none>)";
    assertThat(sendAs("MKCOL",book,create,aliceAuth,"Content-Type","application/xml","If",tag+negate)
        .statusCode()).isEqualTo(201);
    assertThat(sendAs("MKCOL",book,create,aliceAuth,"Content-Type","application/xml","If",negate)
        .statusCode()).isEqualTo(405);
    var put=sendAs("PUT",book+"a.vcf",contact("probe"),aliceAuth);
    String other="<https://calendar.example/team/dav"+book+"a.vcf> ([";
    String valid=other+put.headers().firstValue("ETag").orElseThrow()+"])";
    assertThat(sendAs("MKCOL",home+"other/",create,aliceAuth,"Content-Type","application/xml",
        "If",other+"\"stale\"])").statusCode()).isEqualTo(412);
    assertThat(sendAs("MKCOL",home+"other/",create,aliceAuth,"Content-Type","application/xml",
        "If",valid).statusCode()).isEqualTo(201);
    assertThat(sendAs("DELETE",book,"",aliceAuth,"Depth","0").statusCode()).isEqualTo(400);
    assertThat(sendAs("GET",book+"a.vcf","",aliceAuth).body()).isEqualTo(contact("probe"));
  }

  @Test
  void projectedAndNegotiatedConversionsFailPerResourceAndDoNotRewriteState() throws Exception {
    String book=home+"data/";
    createBook(book);
    for(String version:List.of("3.0","4.0")){
      String member=book+version+".vcf", target=version.equals("3.0")?"4.0":"3.0";
      String extra=version.equals("3.0")?"CLASS:PRIVATE":
          "EMAIL;PID=1.1:test@example.com\r\nCLIENTPIDMAP:1;urn:uuid:source";
      String value=new String(VCardTest.source(version,extra),StandardCharsets.UTF_8)
          .replace("urn:uuid:probe","urn:uuid:"+version);
      String tag=sendAs("PUT",member,value,aliceAuth).headers().firstValue("ETag").orElseThrow();
      var before=page(book,"");
      String accept="text/vcard;version="+target+";q=1, text/vcard;version="+version+";q=0";
      var get=sendAs("GET",member,"",aliceAuth,"Accept",accept);
      assertThat(get.statusCode()).isEqualTo(415);
      assertThat(get.body()).contains("supported-address-data-conversion").doesNotContain("PRIVATE","source");
      assertThat(get.headers().allValues("Vary")).contains("Accept");
      var head=sendAs("HEAD",member,"",aliceAuth,"Accept",accept);
      assertThat(head.statusCode()).isEqualTo(415);
      assertThat(head.body()).isEmpty();
      for (String projection:List.of("","<c:prop name='FN'/>")){
        String request="<c:addressbook-multiget xmlns='DAV:' xmlns:c='"+Contact.NS+"'>"
            +"<prop><c:address-data version='"+target+"'>"+projection+"</c:address-data></prop>"
            +"<href>/team/dav"+member+"</href></c:addressbook-multiget>";
        var response=sendAs("REPORT",book,request,aliceAuth,"Depth","0");
        assertThat(response.statusCode()).isEqualTo(207);
        assertThat(response.body()).contains(member,"415 Unsupported Media Type",
            "supported-address-data-conversion").doesNotContain("Family","PRIVATE","source");
      }
      for (String bad:List.of("BDAY:not-a-date","REV:not-a-timestamp")){
        var rejected=sendAs("PUT",member,value.replace(extra,bad),aliceAuth,"If-Match",tag);
        assertThat(rejected.statusCode()).isEqualTo(403);
        assertThat(rejected.body()).contains("valid-address-data");
      }
      var original=sendAs("GET",member,"",aliceAuth);
      assertThat(original.body()).isEqualTo(value);
      assertThat(original.headers().firstValue("ETag")).hasValue(tag);
      assertThat(page(book,"")).isEqualTo(before);
      assertThat(jdbc.queryForObject("""
          SELECT value FROM public.contact_values v JOIN public.address_objects o ON v.card_id=o.id
          JOIN public.address_books b ON b.id=o.book_id WHERE b.owner_id=? AND o.name=? AND property=?
          """,String.class,alice,version+".vcf",version.equals("3.0")?"CLASS":"CLIENTPIDMAP"))
          .isEqualTo(version.equals("3.0")?"PRIVATE":"1;urn:uuid:source");
    }
  }

  @Test
  void optionalExtensionsDoNotAffectTypedQueriesOrProjections() throws Exception {
    var book=home+"filter/";
    createBook(book);
    var value=contact("typed").replace("FN:Test","FN:Family\\, Given\r\nNOTE:one\\ntwo\r\n"
        +"item.EMAIL;TYPE=\"home,work\":a@b");
    assertThat(sendAs("PUT",book+"typed.vcf",value,aliceAuth).statusCode()).isEqualTo(201);
    String hint="<x:hint><prop-filter name='MISSING'/></x:hint>";
    String query="<addressbook-query xmlns='"+Contact.NS+"' xmlns:D='DAV:' xmlns:x='urn:test'>"
        +hint+"<D:prop><address-data version='4.0'>"+hint+"<prop name='FN'>"+hint+"</prop>"
        +"</address-data></D:prop><filter test='allof'>"+hint+"<prop-filter name='FN'>"+hint
        +"<text-match match-type='equals'>Family, Given</text-match></prop-filter>"
        +"<prop-filter name='NOTE'><text-match match-type='equals'>one&#10;two</text-match></prop-filter>"
        +"<prop-filter name='EMAIL'><param-filter name='type'>"+hint
        +"<text-match match-type='equals'>work</text-match></param-filter></prop-filter>"
        +"</filter></addressbook-query>";
    var result=sendAs("REPORT",book,query,aliceAuth,"Depth","1");
    assertThat(result.statusCode()).isEqualTo(207);
    assertThat(result.body()).contains("typed.vcf","FN:Family\\, Given").doesNotContain("NOTE:", "a@b");
    assertThat(sendAs("REPORT",book,query.replace("</param-filter>","<is-not-defined/></param-filter>"),
        aliceAuth,"Depth","1").body()).contains("supported-filter");
    assertThat(sendAs("REPORT",book,query.replace("</address-data>","<allprop/></address-data>"),
        aliceAuth,"Depth","1").statusCode()).isEqualTo(400);
  }

  @Test
  void selectorsRequireOneFormAndIgnoreOrderingAndExtensionSubtrees() throws Exception {
    var book=home+"selectors/";
    createBook(book);
    for (String target:List.of(book,home,"/principals/")) {
      String selection="<propfind xmlns='DAV:'><allprop/><x:hint xmlns:x='urn:test'><propname/></x:hint>"
          +"<include><owner/></include></propfind>";
      assertThat(sendAs("PROPFIND",target,selection,aliceAuth,"Depth","0").statusCode()).isEqualTo(207);
      var reversed="<propfind xmlns='DAV:'><include><owner/></include><allprop/></propfind>";
      assertThat(sendAs("PROPFIND",target,reversed,aliceAuth,"Depth","0").statusCode()).isEqualTo(207);
      for (String broken:List.of("<allprop/><propname/>","<include/>","<prop/><allprop/>",
          "<prop><owner>data</owner></prop>","<include/>unexpected<allprop/>"))
        assertThat(sendAs("PROPFIND",target,"<propfind xmlns='DAV:'>"+broken+"</propfind>",aliceAuth,
            "Depth","0").statusCode()).as(target+" "+broken).isEqualTo(400);
    }
    String ns=" xmlns='"+Contact.NS+"' xmlns:D='DAV:'>";
    for (String broken:List.of("<addressbook-query"+ns+"<filter/><D:prop/><D:propname/></addressbook-query>",
        "<addressbook-query"+ns+"<limit><nresults>5</nresults></limit><filter/>text</addressbook-query>",
        "<addressbook-multiget"+ns+"<D:href>/bad</D:href><D:include/></addressbook-multiget>"))
      assertThat(sendAs("REPORT",book,broken,aliceAuth,"Depth","0").statusCode()).isEqualTo(400);
    String reordered="<addressbook-query"+ns+"<filter><prop-filter name='TEL'><param-filter name='TYPE'/>"
        +"<text-match>hello</text-match></prop-filter></filter><D:propname/></addressbook-query>";
    assertThat(sendAs("REPORT",book,reordered,aliceAuth,"Depth","1").statusCode()).isEqualTo(207);
  }

  @Test
  void accessControlDiscoveryCoversTheDavNamespaceWithoutExtendingAclWrites() throws Exception {
    String book=home+"options/",member=book+"contact.vcf";
    createBook(book);
    assertThat(sendAs("PUT",member,contact("options"),aliceAuth).statusCode()).isEqualTo(201);
    for (String target:List.of("/","/addressbooks/",home,"/principals/","/principals/"+alice+"/",book,member)) {
      var reply=sendAs("OPTIONS",target,"",aliceAuth);
      assertThat(reply.statusCode()).as(target).isEqualTo(200);
      var dav=List.of(reply.headers().firstValue("DAV").orElseThrow().split(",\\s*"));
      assertThat(dav).as(target).contains("1","3","access-control","addressbook").doesNotContain("2");
      var allow=List.of(reply.headers().firstValue("Allow").orElseThrow().split(",\\s*"));
      assertThat(allow.contains("ACL")).as(target).isEqualTo(target.equals(book));
      assertThat(dav.contains("sync-collection")).as(target).isEqualTo(target.equals(book));
    }
  }

  @Test
  void effectiveAndGrantedPrivilegesExcludeAbstractLeaves() throws Exception {
    String book=home+"rights/",member=book+"entry.vcf";
    createBook(book);
    assertThat(sendAs("PUT",member,contact("owner"),aliceAuth).statusCode()).isEqualTo(201);
    for (String path:List.of(book,member)) {
      var options=sendAs("OPTIONS",path,"",aliceAuth);
      assertThat(options.headers().firstValue("DAV").orElseThrow()).contains("access-control");
      String request="<propfind xmlns='DAV:'><prop><owner/><group/><acl/><acl-restrictions/>"
          +"<supported-privilege-set/><current-user-privilege-set/><inherited-acl-set/>"
          +"<principal-collection-set/></prop></propfind>";
      var response=sendAs("PROPFIND",path,request,aliceAuth,"Depth","0");
      assertThat(response.statusCode()).isEqualTo(207);
      assertThat(response.body()).contains("group","inherited-acl-set","grant-only","no-invert",
          "principal-collection-set","protected").doesNotContain("404 Not Found");
      var root=org.busystack.dav.protocol.DavXml.parse(response.body().getBytes(StandardCharsets.UTF_8));
      var abstractNames=new java.util.HashSet<String>();
      var privileges=root.getElementsByTagNameNS("DAV:","abstract");
      for(int i=0;i<privileges.getLength();i++){
        var supported=(Element)privileges.item(i).getParentNode();
        var key=org.busystack.dav.protocol.DavXml.required(supported,"DAV:","privilege");
        abstractNames.add(key.getFirstChild().getLocalName());
      }
      assertThat(abstractNames).contains("write-properties","read-acl").doesNotContain("all");
      for (String selector:List.of("current-user-privilege-set","grant")) {
        var set=(Element)root.getElementsByTagNameNS("DAV:",selector).item(0);
        var names=org.busystack.dav.protocol.DavXml.children(set,"DAV:","privilege").stream()
            .map(p->p.getFirstChild().getLocalName()).toList();
        assertThat(names).contains("all").doesNotContainAnyElementsOf(abstractNames);
      }
    }
  }

  @Test
  void recursiveTransfersReportInvalidLegacyMembersBeforeOverwriting() throws Exception {
    var source=home+"legacy/";
    var target=home+"target/";
    createBook(source);
    createBook(target);
    var bytes=contact("legacy");
    var malformed=bytes.replace("FN:Test","FN:Test\r\nBDAY:invalid");
    assertThat(sendAs("PUT",target+"keep",contact("keep"),aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("PUT",source+"bad",bytes,aliceAuth).statusCode()).isEqualTo(201);
    assertThat(jdbc.update("""
        UPDATE public.address_objects o SET content=? FROM public.address_books b
        WHERE b.id=o.book_id AND b.owner_id=? AND b.name='legacy' AND o.name='bad'
        """,malformed.getBytes(StandardCharsets.UTF_8),alice)).isOne();
    for (String method:List.of("MOVE","COPY")) {
      var response=sendAs(method,source,"",aliceAuth,"Destination","https://calendar.example/team/dav"+target);
      assertThat(response.statusCode()).isEqualTo(207);
      assertThat(response.body()).contains(source+"bad","403 Forbidden","valid-address-data")
          .doesNotContain("424 Failed Dependency","201 Created","204 No Content");
      assertThat(sendAs("GET",source+"bad","",aliceAuth).body()).isEqualTo(malformed);
      assertThat(sendAs("GET",target+"keep","",aliceAuth).body()).isEqualTo(contact("keep"));
    }
  }

  private static List<Element> children(Element p, String name) {
    List<Element> direct=new java.util.ArrayList<>();
    for(var n=p.getFirstChild();n!=null;n=n.getNextSibling())
      if(n instanceof Element e && "DAV:".equals(e.getNamespaceURI()) && e.getLocalName().equals(name))
        direct.add(e);
    return direct;
  }

  private static Element single(Element p, String name){
    var matches=children(p,name);
    assertThat(matches).as(name).hasSize(1);
    return matches.getFirst();
  }

  private static String privilegeName(Element p) {
    var first=p.getFirstChild();
    assertThat(first.getNamespaceURI()).isEqualTo("DAV:");
    assertThat(first.getNextSibling()).isNull();
    return first.getLocalName();
  }

  // Independent wire model for RFC 3744 §§3.1–3.12, 5.3–5.6. No production privilege table is reused.
  private void checkRights(String path,String auth,boolean owner,boolean writable,boolean collection)
      throws Exception {
    var request="<propfind xmlns='DAV:'><prop><owner/><group/><supported-privilege-set/>"
        +"<current-user-privilege-set/><acl/><acl-restrictions/><inherited-acl-set/>"
        +"<principal-collection-set/></prop></propfind>";
    var reply=sendAs("PROPFIND",path,request,auth,"Depth","0");
    assertThat(reply.statusCode()).isEqualTo(207);
    var doc=javax.xml.parsers.DocumentBuilderFactory.newNSInstance().newDocumentBuilder()
        .parse(new java.io.ByteArrayInputStream(reply.body().getBytes(StandardCharsets.UTF_8)));
    var stat=single(single(doc.getDocumentElement(),"response"),"propstat");
    assertThat(single(stat,"status").getTextContent()).contains("200 OK");
    var props=single(stat,"prop");
    var root=single(single(props,"supported-privilege-set"),"supported-privilege");
    var tree=new java.util.LinkedHashMap<String,java.util.Set<String>>();
    var abstracts=new java.util.HashSet<String>();
    var queue=new java.util.ArrayDeque<Element>();
    queue.add(root);
    while(!queue.isEmpty()) {
      var node=queue.remove();
      String name=privilegeName(single(node,"privilege"));
      assertThat(single(node,"description").getAttributeNS(javax.xml.XMLConstants.XML_NS_URI,"lang"))
          .isNotBlank();
      var keys=new java.util.LinkedHashSet<String>();
      for (var child:children(node,"supported-privilege")) {
        assertThat(keys.add(privilegeName(single(child,"privilege")))).isTrue();
        queue.add(child);
      }
      assertThat(tree.put(name,keys)).as("a unique acyclic tree").isNull();
      if(!children(node,"abstract").isEmpty())abstracts.add(name);
    }
    var rootNames=collection?List.of("read","write","write-acl"):List.of("read","write");
    assertThat(tree.get("all")).containsExactlyInAnyOrderElementsOf(rootNames);
    assertThat(tree.get("read")).containsExactlyInAnyOrder("read-current-user-privilege-set","read-acl");
    assertThat(tree.get("write")).containsExactlyInAnyOrder("write-content","write-properties","bind","unbind");
    assertThat(tree).hasSize(rootNames.size()+7);
    var concrete=new java.util.HashSet<>(tree.keySet());
    concrete.removeAll(abstracts);
    assertThat(concrete).containsExactlyInAnyOrder("all","read","write");
    var effective=children(single(props,"current-user-privilege-set"),"privilege").stream()
        .map(AddressBooksIT::privilegeName).toList();
    assertThat(effective).containsExactlyInAnyOrderElementsOf(owner?List.of("all","read","write"):
        writable?List.of("read","write"):List.of("read"));
    assertThat(single(single(props,"owner"),"href").getTextContent()).endsWith("/principals/"+alice+"/");
    assertThat(single(props,"group").getTextContent()).isEmpty();
    var restrictions=single(props,"acl-restrictions");
    single(restrictions,"no-invert");
    single(restrictions,"grant-only");
    assertThat(single(single(props,"principal-collection-set"),"href").getTextContent()).endsWith("/principals/");
    var entries=children(single(props,"acl"),"ace");
    assertThat(entries).hasSize(2);
    single(entries.getFirst(),"protected");
    for (var ace:entries) {
      var granted=children(single(ace,"grant"),"privilege").stream().map(AddressBooksIT::privilegeName).toList();
      assertThat(granted).isNotEmpty().isSubsetOf(concrete);
    }
    var sources=children(single(props,"inherited-acl-set"),"href");
    if(collection)assertThat(sources).isEmpty();
    else {
      String href=single(single(entries.getLast(),"inherited"),"href").getTextContent();
      assertThat(href).endsWith(path.substring(0,path.lastIndexOf('/')+1));
      assertThat(sources).extracting(Element::getTextContent).containsExactly(href);
    }
  }

  private static String acl(UUID target,boolean write){
    return "<acl xmlns='DAV:'><ace><principal><href>/team/dav/principals/"+target
        +"/</href></principal><grant><privilege><read/></privilege>"
        +(write?"<privilege><write/></privilege>":"")+"</grant></ace></acl>";
  }

  @Test
  void writeAggregateMatchesConcreteOperationsForOwnersAndRecipients() throws Exception {
    var book=home+"model/";
    var file=book+"a.vcf";
    createBook(book);
    var content=contact("one");
    assertThat(sendAs("PUT",file,content,aliceAuth).statusCode()).isEqualTo(201);
    var adminName="admin"+UUID.randomUUID().toString().substring(0,8);
    UUID admin=accounts.provision(adminName,"Admin","a distinct personal password",true);
    var adminAuth=basic(adminName,accounts.issueDavCredential(admin,"client",Instant.now().plusSeconds(600)).secret());
    for(String actor:List.of(adminAuth,bobAuth)){
      for(String path:List.of(book,file)){
        assertThat(sendAs("GET",path,"",actor).statusCode()).isEqualTo(404);
        assertThat(sendAs("PROPFIND",path,"",actor,"Depth","0").statusCode()).isEqualTo(404);
      }
    }
    assertThat(sendAs("ACL",book,acl(bob,false),aliceAuth).statusCode()).isEqualTo(200);
    for(String path:List.of(book,file)){
      checkRights(path,aliceAuth,true,true,path.equals(book));
      checkRights(path,bobAuth,false,false,path.equals(book));
    }
    var patch="<propertyupdate xmlns='DAV:'><set><prop><note xmlns='urn:note'>1</note></prop></set></propertyupdate>";
    for(String path:List.of(book,file))
      assertThat(sendAs("PROPPATCH",path,patch,bobAuth).body()).contains("need-privileges");
    assertThat(sendAs("PUT",file,content,bobAuth).statusCode()).isEqualTo(403);
    assertThat(sendAs("PUT",book+"other",contact("two"),bobAuth).statusCode()).isEqualTo(403);
    assertThat(sendAs("DELETE",file,"",bobAuth).statusCode()).isEqualTo(403);
    for (String p:List.of("write-content","write-properties","bind","unbind","write-acl","read-acl",
        "read-current-user-privilege-set")){
      var result=sendAs("ACL",book,acl(bob,true).replace("<write/>","<"+p+"/>"),aliceAuth);
      assertThat(result.statusCode()).isEqualTo(403);
      assertThat(result.body()).contains("no-abstract");
    }
    assertThat(sendAs("PUT",file,content,bobAuth).statusCode()).isEqualTo(403);
    var group=UUID.randomUUID();
    jdbc.update("INSERT INTO public.sharing_groups(id,name,created_by) VALUES (?,?,?)",group,"Group-"+group,alice);
    jdbc.update("INSERT INTO public.sharing_group_members(group_id,account_id) VALUES (?,?)",group,bob);
    assertThat(sendAs("ACL",book,acl(group,true),aliceAuth).statusCode()).isEqualTo(200);
    for(String path:List.of(book,file)){
      checkRights(path,bobAuth,false,true,path.equals(book));
      assertThat(sendAs("PROPPATCH",path,patch,bobAuth).body()).contains("200 OK");
    }
    assertThat(sendAs("PUT",file,content.replace("Test","Edited"),bobAuth).statusCode()).isEqualTo(204);
    assertThat(sendAs("PUT",book+"other",contact("two"),bobAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("DELETE",book+"other","",bobAuth).statusCode()).isEqualTo(204);
    assertThat(sendAs("ACL",book,acl(bob,true),bobAuth).statusCode()).isEqualTo(403);
    assertThat(sendAs("DELETE",book,"",bobAuth).statusCode()).isEqualTo(403);
    assertThat(sendAs("GET",file,"",adminAuth).statusCode()).isEqualTo(404);
    assertThat(sendAs("GET",file,"",aliceAuth).body()).contains("FN:Edited");
  }

  @Test
  void hiddenResourcesStayHiddenInOptionsHomeAndExpansion() throws Exception {
    var book=home+"private/";
    createBook(book);
    assertThat(sendAs("PUT",book+"a",contact("one"),aliceAuth).statusCode()).isEqualTo(201);
    var bobBook="/addressbooks/"+bob+"/links/";
    String make="<mkcol xmlns='DAV:'><set><prop><resourcetype><collection/>"
        +"<addressbook xmlns='urn:ietf:params:xml:ns:carddav'/></resourcetype></prop></set></mkcol>";
    assertThat(sendAs("MKCOL",bobBook,make,bobAuth,"Content-Type","application/xml").statusCode()).isEqualTo(201);
    String patch="<propertyupdate xmlns='DAV:'><set><prop><p:link xmlns:p='urn:ref'><href>/team/dav"
        +book+"a</href></p:link></prop></set></propertyupdate>";
    assertThat(sendAs("PROPPATCH",bobBook,patch,bobAuth).body()).contains("200 OK");
    String expand="<expand-property xmlns='DAV:'><property name='link' namespace='urn:ref'>"
        +"<property name='getetag'/></property></expand-property>";
    for(String path:List.of(book,book+"a","/principals/"+alice+"/",home)){
      assertThat(sendAs("OPTIONS",path,"",bobAuth).statusCode()).as(path).isEqualTo(404);
    }
    assertThat(sendAs("ACL",book,acl(bob,false),aliceAuth).statusCode()).isEqualTo(200);
    assertThat(sendAs("REPORT",bobBook,expand,bobAuth).body()).contains("getetag");
    String listing="<propfind xmlns='DAV:'><prop><resourcetype/></prop></propfind>";
    assertThat(sendAs("PROPFIND","/addressbooks/"+bob+"/",listing,bobAuth,"Depth","1").body()).contains(book);
    jdbc.update("UPDATE public.accounts SET enabled=false WHERE id=?",alice);
    assertThat(sendAs("OPTIONS",book,"",bobAuth).statusCode()).isEqualTo(404);
    assertThat(sendAs("GET",book+"a","",bobAuth).statusCode()).isEqualTo(404);
    assertThat(sendAs("PROPFIND","/addressbooks/"+bob+"/",listing,bobAuth,"Depth","1").body()).doesNotContain(book);
    assertThat(sendAs("REPORT",bobBook,expand,bobAuth).body()).contains("404 Not Found").doesNotContain("getetag");
  }

  @Test
  void reportReferencesCannotFetchCardsThroughAnObsoleteVisibilityDecision() throws Exception {
    String book=home+"referenced/";
    createBook(book);
    assertThat(sendAs("ACL",book,acl(bob,false),aliceAuth).statusCode()).isEqualTo(200);
    var observed=controller.visibleBooks(bob).getFirst();
    assertThat(sendAs("PUT",book+"first",contact("original"),aliceAuth).statusCode()).isEqualTo(201);
    var names=new java.util.ArrayList<String>();
    controller.visitCards(observed,null,entry->names.add(entry.name()));
    assertThat(names).containsExactly("first");
    names.clear();
    // Pause discovery after resolving the book but before dereferencing it.
    assertThat(sendAs("ACL",book,"<acl xmlns='DAV:'/>",aliceAuth).statusCode()).isEqualTo(200);
    assertThat(sendAs("PUT",book+"after",contact("new"),aliceAuth).statusCode()).isEqualTo(201);
    controller.visitCards(observed,null,entry->names.add(entry.name()));
    controller.visitCards(observed,"after",entry->names.add(entry.name()));
    assertThat(names).isEmpty();
    assertThat(sendAs("ACL",book,acl(bob,false),aliceAuth).statusCode()).isEqualTo(200);
    controller.visitCards(observed,"after",entry->names.add(entry.name()));
    assertThat(names).isEmpty();
    controller.visitCards(controller.visibleBooks(bob).getFirst(),"after",entry->names.add(entry.name()));
    assertThat(names).containsExactly("after");
  }

  @Test
  void disablingAnyParticipantOrRecoveryInvalidatesCursorsAndCompletedTokens() throws Exception {
    var book=home+"tokens/";
    createBook(book);
    for(String path:List.of("a","b"))
      assertThat(sendAs("PUT",book+path,contact(path),aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("ACL",book,acl(bob,false),aliceAuth).statusCode()).isEqualTo(200);
    for(String transition:List.of("reader","owner","recovery")){
      String first=token(page(book,""));
      String last=token(page(book,first));
      assertThat(page(book,last)).doesNotContain("404 Not Found","507 Insufficient");
      if(transition.equals("recovery")){
        jdbc.update("UPDATE public.system_state SET recovery_epoch=gen_random_uuid()");
      }else{
        UUID id=transition.equals("reader")?bob:alice;
        jdbc.update("UPDATE public.accounts SET enabled=false WHERE id=?",id);
        assertThat(sendAs("GET",book+"a","",bobAuth).statusCode()).isEqualTo(id.equals(bob)?401:404);
        jdbc.update("UPDATE public.accounts SET enabled=true WHERE id=?",id);
      }
      for(String stale:List.of(first,last)){
        var report="<sync-collection xmlns='DAV:'><sync-token>"+stale+"</sync-token>"
            +"<sync-level>1</sync-level><prop><getetag/></prop></sync-collection>";
        var reply=sendAs("REPORT",book,report,aliceAuth,"Depth","0");
        assertThat(reply.statusCode()).as(transition).isEqualTo(403);
        assertThat(reply.body()).contains("valid-sync-token").doesNotContain("getetag");
      }
      assertThat(sendAs("GET",book+"a","",aliceAuth).body()).isEqualTo(contact("a"));
    }
  }

  @Test
  void rejectIgnoredEntitiesBeforeMutationAndAuthorizeBeforeConditions() throws Exception {
    var book=home+"entities/";
    var item=book+"0";
    createBook(book);
    var card=contact("original");
    var etag=sendAs("PUT",item,card,aliceAuth).headers().firstValue("ETag").orElseThrow();
    var before=token(page(book,""));
    for(String method:List.of("GET","HEAD","DELETE","COPY","MOVE","OPTIONS")){
      var answer=sendAs(method,item,"unexpected",aliceAuth,"Destination","/team/dav"+book+"other");
      assertThat(answer.statusCode()).as(method).isEqualTo(415);
    }
    assertThat(sendAs("GET",book+"other","",aliceAuth).statusCode()).isEqualTo(404);
    assertThat(sendAs("PUT",item,card,aliceAuth,"Content-Range","bytes 0-1/2").statusCode()).isEqualTo(400);
    assertThat(sendAs("PUT",item,card,aliceAuth,"Content-Encoding","gzip").statusCode()).isEqualTo(415);
    var current=sendAs("GET",item,"",aliceAuth);
    assertThat(current.body()).isEqualTo(card);
    assertThat(current.headers().firstValue("ETag")).hasValue(etag);
    assertThat(token(page(book,before))).isEqualTo(before);
    String modified=current.headers().firstValue("Last-Modified").orElseThrow();
    var cached=sendAs("GET",item,"",aliceAuth,"If-Modified-Since",modified);
    assertThat(cached.statusCode()).isEqualTo(304);
    assertThat(cached.headers().firstValue("ETag")).hasValue(etag);
    assertThat(sendAs("GET",item,"",aliceAuth,"If-None-Match","\"other\"","If-Modified-Since",modified)
        .statusCode()).isEqualTo(200);
    var head=sendAs("HEAD",item,"",aliceAuth);
    assertThat(head.body()).isEmpty();
    assertThat(head.headers().firstValue("Last-Modified")).hasValue(modified);
    assertThat(head.headers().firstValueAsLong("Content-Length")).hasValue(card.getBytes(StandardCharsets.UTF_8).length);
    for(String target:List.of("/",home,"/principals/",book,item)) {
      assertThat(sendAs("PROPFIND",target,"",aliceAuth,"Depth","0","If-None-Match","*")
          .statusCode()).as(target).isEqualTo(412);
      assertThat(sendAs("PROPFIND",target,"",aliceAuth,"Depth","0","If","([\"missing\"])")
          .statusCode()).as(target).isEqualTo(412);
    }
    for(String condition:List.of("wrong","([\"stale\"])")){
      assertThat(sendAs("DELETE",item,"",bobAuth,"If",condition).statusCode()).isEqualTo(404);
      assertThat(sendAs("GET",book+"missing","",aliceAuth,"If",condition).statusCode()).isEqualTo(404);
    }
    assertThat(sendAs("ACL",book,acl(bob,true),aliceAuth).statusCode()).isEqualTo(200);
    for(String condition:List.of("wrong","([\"stale\"])")){
      var denied=sendAs("MOVE",book,"",bobAuth,"Destination","/team/dav/addressbooks/"+bob+"/renamed/",
          "If",condition,"If-Match","\"stale\"");
      assertThat(denied.statusCode()).isEqualTo(403);
      assertThat(denied.body()).contains("need-privileges","unbind");
    }
    assertThat(sendAs("GET",item,"",aliceAuth).body()).isEqualTo(card);
  }

  @Test
  void xmlMediaTypesAndMixedContentAreCheckedBeforeFilterExecution() throws Exception {
    String book=home+"charset/";
    createBook(book);
    String update="<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
        +"<propertyupdate xmlns='DAV:'><set><prop><label xmlns='urn:city'>Zürich</label></prop></set></propertyupdate>";
    var patch=request(book,aliceAuth).header("Content-Type","application/xml; charset=ISO-8859-1")
        .method("PROPPATCH",HttpRequest.BodyPublishers.ofString(update,StandardCharsets.ISO_8859_1));
    assertThat(http.send(patch.build(),HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(207);
    assertThat(sendAs("PROPFIND",book,"",aliceAuth,"Depth","0").body()).contains("Zürich");
    assertThat(sendAs("PROPPATCH",book,update,aliceAuth,"Content-Type","text/vcard").statusCode()).isEqualTo(415);
    String root="<addressbook-query xmlns='"+Contact.NS+"' xmlns:D='DAV:'>";
    for (var selector:List.of("<address-data>literal</address-data>",
        "<address-data><prop name='N'>literal</prop></address-data>","<D:getetag>literal</D:getetag>")){
      var query=root+"<D:prop>"+selector+"</D:prop><filter/></addressbook-query>";
      assertThat(sendAs("REPORT",book,query,aliceAuth,"Depth","1").statusCode()).isEqualTo(400);
    }
    for (var filter:List.of("<is-not-defined>x</is-not-defined>","<param-filter name='TYPE'>x</param-filter>",
        "<param-filter name='TYPE'><is-not-defined>x</is-not-defined></param-filter>")){
      var query=root+"<filter><prop-filter name='EMAIL'>"+filter+"</prop-filter></filter></addressbook-query>";
      assertThat(sendAs("REPORT",book,query,aliceAuth,"Depth","1").body()).contains("supported-filter");
    }
    for (var limit:List.of("0","0001","9".repeat(90),"+1","-1","３")){
      var query=root+"<filter/><limit><nresults>"+limit+"</nresults></limit></addressbook-query>";
      assertThat(sendAs("REPORT",book,query,aliceAuth,"Depth","1").statusCode())
          .as(limit).isEqualTo(limit.matches("[0-9]+")?207:400);
    }
  }

  @Test
  void malformedSyncAndExpiredPagesDoNotAdvanceWatermarks() throws Exception {
    String book=home+"expired/";
    createBook(book);
    for(String member:List.of("a","b")) assertThat(sendAs("PUT",book+member,contact(member),aliceAuth).statusCode()).isEqualTo(201);
    var first=token(page(book,""));
    var last=token(page(book,first));
    String report="<sync-collection xmlns='DAV:'><sync-token/><sync-level>1</sync-level>"
        +"<prop><getetag/></prop></sync-collection>";
    for(String broken:List.of(report.replace("<sync-token/>",""),report.replace("<sync-token/>","<sync-token/><sync-token/>"),
        report.replace("<prop><getetag/></prop>",""),report.replace("<prop>","<limit/><prop>"),
        report.replace("<prop>","<limit><nresults>+1</nresults></limit><prop>"),report.replace("<prop>","<prop>data")))
      assertThat(sendAs("REPORT",book,broken,aliceAuth,"Depth","0").statusCode()).as(broken).isEqualTo(400);
    var unsupported=sendAs("REPORT",book,report.replace(">1<",">infinite<"),aliceAuth,"Depth","0");
    assertThat(unsupported.statusCode()).isEqualTo(403);
    assertThat(unsupported.body()).contains("sync-traversal-supported");
    jdbc.update("UPDATE public.contact_pages SET expires_at=now()-interval '1 day' WHERE id=?",
        UUID.fromString(first.substring(first.lastIndexOf(':')+1)));
    var expired=sendAs("REPORT",book,report.replace("<sync-token/>","<sync-token>"+first+"</sync-token>"),aliceAuth,"Depth","0");
    assertThat(expired.statusCode()).isEqualTo(403);
    assertThat(expired.body()).contains("valid-sync-token").doesNotContain("getetag");
    var fresh=token(page(book,""));
    assertThat(fresh).isNotEqualTo(first);
    assertThat(token(page(book,fresh))).isEqualTo(last);
    assertThat(token(page(book,last))).isEqualTo(last);
  }

  @Test
  void exhaustiveLargeBookQueryDoesNotTruncateTheCandidateSet() throws Exception {
    String book=home+"large/";
    createBook(book);
    UUID id=jdbc.queryForObject("SELECT id FROM public.address_books WHERE owner_id=? AND name='large'",UUID.class,alice);
    int total=1201;
    // Give the in-memory matcher independent data, including a rare parameter
    // that is not indexed. The final match is beyond the response limit.
    jdbc.update("""
        INSERT INTO public.address_objects(book_id,name,uid,content,version,etag)
        SELECT ?,lpad(i::text,4,'0')||'.vcf','urn:uuid:'||i,
          convert_to('BEGIN:VCARD'||chr(13)||chr(10)||'VERSION:4.0'||chr(13)||chr(10)||
            'UID:urn:uuid:'||i||chr(13)||chr(10)||'FN:Entry '||i||chr(13)||chr(10)||
            'NOTE:'||repeat('x',1024)||chr(13)||chr(10)||
            'item1.X-LOCAL;X-CATEGORY='||CASE WHEN i%23=0 OR i=? THEN 'Équipe' ELSE 'Local' END||
            ':one'||chr(13)||chr(10)||'END:VCARD'||chr(13)||chr(10),'UTF8'),
          '4.0',chr(34)||i||chr(34)
          FROM generate_series(1,?) i
        """,id,total,total);
    jdbc.update("""
        INSERT INTO public.contact_changes(book_id,revision,name,content,etag,version,modified_at)
        SELECT book_id,row_number() OVER (ORDER BY name),name,content,etag,version,modified_at
          FROM public.address_objects WHERE book_id=?
        """,id);
    jdbc.update("UPDATE public.address_books SET revision=? WHERE id=?",total,id);
    String query="<addressbook-query xmlns='"+Contact.NS+"' xmlns:D='DAV:'><D:prop><D:getetag/></D:prop>"
        +"<filter><prop-filter name='X-LOCAL'><param-filter name='X-CATEGORY'><text-match match-type='equals'>"
        +"équipe</text-match></param-filter></prop-filter></filter></addressbook-query>";
    long start=System.nanoTime();
    var response=sendAs("REPORT",book,query,aliceAuth,"Depth","1");
    assertThat(response.statusCode()).isEqualTo(207);
    var xml=org.busystack.dav.protocol.DavXml.parse(response.body().getBytes(StandardCharsets.UTF_8));
    var expected=new java.util.ArrayList<String>();
    for (int i=1;i<=total;i++) if (i%23==0||i==total)
      expected.add("https://calendar.example/team/dav"+book+String.format(java.util.Locale.ROOT,"%04d.vcf",i));
    assertThat(children(xml,"response")).extracting(e->single(e,"href").getTextContent()).containsExactlyElementsOf(expected);
    long elapsed=System.nanoTime()-start;
    System.out.printf("CardDAV exhaustive search cards=%d matches=%d heapLimitBytes=%d elapsedMillis=%d%n",
        total,expected.size(),Runtime.getRuntime().maxMemory(),elapsed/1000000);
    String all=query.replaceAll("<prop-filter.*</prop-filter>","");
    var limited=sendAs("REPORT",book,all,aliceAuth,"Depth","1");
    assertThat(limited.statusCode()).isEqualTo(207);
    var limitXml=org.busystack.dav.protocol.DavXml.parse(limited.body().getBytes(StandardCharsets.UTF_8));
    assertThat(children(limitXml,"response")).hasSize(1001);
    assertThat(limited.body()).contains("507 Insufficient Storage","number-of-matches-within-limits")
        .doesNotContain("1001.vcf");
    assertThat(sendAs("REPORT",book,query,bobAuth,"Depth","1").statusCode()).isEqualTo(404);
  }

  @Test
  void namespaceAclAndPrincipalReportsHonorVisibleMembership() throws Exception {
    String book=home+"groups/";
    var root=sendAs("PROPFIND","/","",aliceAuth,"Depth","1");
    assertThat(root.body()).contains("/team/dav/addressbooks/","/team/dav/principals/").doesNotContain(home);
    var homes=sendAs("PROPFIND","/addressbooks/","",aliceAuth,"Depth","1");
    assertThat(homes.body()).contains(home).doesNotContain(bob.toString());
    assertThat(sendAs("PUT",book+"absent",contact("absent"),aliceAuth).statusCode()).isEqualTo(409);
    assertThat(sendAs("PUT",book+"absent",contact("absent"),bobAuth).statusCode()).isEqualTo(404);
    createBook(book);
    UUID group=UUID.randomUUID();
    jdbc.update("INSERT INTO public.sharing_groups(id,name,created_by) VALUES (?,?,?)",group,"Office-"+group,alice);
    jdbc.update("INSERT INTO public.sharing_group_members(group_id,account_id) VALUES (?,?)",group,bob);
    assertThat(sendAs("ACL",book,acl(group,false),aliceAuth).statusCode()).isEqualTo(200);
    String explicit="<propfind xmlns='DAV:'><prop><owner/><group/><acl/><acl-restrictions/>"
        +"<supported-privilege-set/><current-user-privilege-set/><inherited-acl-set/>"
        +"<principal-collection-set/><supported-report-set/><current-user-principal/></prop></propfind>";
    for (var path:List.of("/","/addressbooks/",home,"/principals/","/principals/"+alice+"/","/principals/"+group+"/")){
      var reply=sendAs("PROPFIND",path,explicit,aliceAuth,"Depth","0");
      assertThat(reply.statusCode()).isEqualTo(207);
      assertThat(reply.body()).contains("200 OK","protected","grant-only","no-invert","expand-property",
          "principal-property-search","principal-search-property-set","acl-principal-prop-set")
          .doesNotContain("404 Not Found","sync-collection");
      var document=org.busystack.dav.protocol.DavXml.parse(reply.body().getBytes(StandardCharsets.UTF_8));
      var props=single(single(single(document,"response"),"propstat"),"prop");
      var privileges=children(single(props,"current-user-privilege-set"),"privilege")
          .stream().map(AddressBooksIT::privilegeName).toList();
      if (path.equals(home)) assertThat(privileges).containsExactlyInAnyOrder("read","write","all");
      else if (path.equals("/")||path.equals("/addressbooks/")) assertThat(privileges).containsExactlyInAnyOrder("read","all");
      else assertThat(privileges).containsExactlyInAnyOrder("read","read-acl","all");
      assertThat(sendAs("PROPFIND",path,"",aliceAuth,"Depth","0").body())
          .doesNotContain("current-user-privilege-set","acl-restrictions","supported-report-set");
      var search=sendAs("REPORT",path,"<principal-search-property-set xmlns='DAV:'/>",aliceAuth,"Depth","0");
      assertThat(search.statusCode()).isEqualTo(200);
      assertThat(search.body()).contains("principal-search-property","displayname","xml:lang");
    }
    var members="<propfind xmlns='DAV:'><prop><group-member-set/><group-membership/>"
        +"<principal-URL/><alternate-URI-set/></prop></propfind>";
    assertThat(sendAs("PROPFIND","/principals/"+group+"/",members,bobAuth,"Depth","0").body())
        .contains("/principals/"+bob+"/","group-member-set","principal-URL","alternate-URI-set");
    assertThat(sendAs("PROPFIND","/principals/"+bob+"/",members,bobAuth,"Depth","0").body())
        .contains("/principals/"+group+"/","group-membership");
    var aces="<acl-principal-prop-set xmlns='DAV:'><prop><displayname/></prop></acl-principal-prop-set>";
    var result=sendAs("REPORT",book,aces,aliceAuth,"Depth","0");
    assertThat(result.statusCode()).isEqualTo(207);
    assertThat(result.body()).contains("Alice &amp; Calendar","Office-"+group).doesNotContain("Bob Tasks");
    assertThat(sendAs("REPORT",book,aces.replace("<prop><displayname/></prop>",""),aliceAuth)
        .statusCode()).isEqualTo(400);
    assertThat(sendAs("REPORT",book,aces.replace("<prop><displayname/></prop>","<extension xmlns='urn:test'/>"),
        aliceAuth).statusCode()).isEqualTo(207);
    var find="<principal-property-search xmlns='DAV:'><property-search><prop><displayname/></prop>"
        +"<match>Office-</match></property-search><prop><displayname/></prop></principal-property-search>";
    assertThat(sendAs("REPORT",book,find,aliceAuth,"Depth","0").body()).doesNotContain("Office-"+group);
    var apply=find.replace("</principal-property-search>","<apply-to-principal-collection-set/></principal-property-search>");
    assertThat(sendAs("REPORT",book,apply,aliceAuth,"Depth","0").body()).contains("Office-"+group);
    for (String broken:List.of(find.replace("<prop><displayname/></prop><match>Office-</match>",
        "<match>Office-</match><prop><displayname/></prop>"),find.replace("<match>Office-</match>",""),
        find.replace("<match>Office-</match>","<match>Office-</match><match/>"),
        find.replace("<property-search>","<apply-to-principal-collection-set/><property-search>")))
      assertThat(sendAs("REPORT","/principals/",broken,aliceAuth,"Depth","0").statusCode()).as(broken).isEqualTo(400);
    for (var problem:java.util.Map.of(
        acl(alice,false),"no-protected-ace-conflict",
        acl(bob,false).replace("</ace>","<protected/></ace>"),"no-protected-ace-conflict",
        acl(bob,false).replace("</ace>","<inherited><href>/dav/</href></inherited></ace>"),"no-inherited-ace-conflict",
        acl(bob,false).replace("<read/>","<vendor/>"),"not-supported-privilege",
        acl(bob,false).replace("<read/>","<write/>"),"no-ace-conflict",
        acl(UUID.randomUUID(),false),"recognized-principal").entrySet()){
      var denied=sendAs("ACL",book,problem.getKey(),aliceAuth);
      assertThat(denied.statusCode()).as(problem.getKey()).isEqualTo(403);
      assertThat(denied.body()).contains(problem.getValue());
    }
    assertThat(sendAs("REPORT",book,aces,aliceAuth,"Depth","0").body()).contains("Office-"+group);
  }

  @Test
  void classThreeXmlHrefAndPropertyRulesApplyAcrossMethods() throws Exception {
    String book=home+"revision/",item=book+"caf%C3%A9%20%2B.vcf",dest=home+"copied/";
    String create="<?xml version='1.0' encoding='UTF-16'?><mkcol xmlns='DAV:'><set><prop><resourcetype>"
        +"<collection/><addressbook xmlns='"+Contact.NS+"'/></resourcetype><displayname>Niño 雪</displayname>"
        +"</prop></set></mkcol>";
    var badText=List.of("<displayname>bad<x xmlns='urn:extension'/></displayname>",
        "<addressbook-description xmlns='"+Contact.NS+"'>bad<x/></addressbook-description>");
    for(String invalid:badText){
      var malformed=create.substring(create.indexOf("<mkcol")).replace("<displayname>",invalid+"<displayname>");
      assertThat(sendAs("MKCOL",book,malformed,aliceAuth,"Content-Type","application/xml").statusCode()).isEqualTo(400);
      assertThat(sendAs("OPTIONS",book,"",aliceAuth).statusCode()).isEqualTo(404);
    }
    var make=request(book,aliceAuth).header("Content-Type","application/xml; charset=ISO-8859-1")
        .method("MKCOL",HttpRequest.BodyPublishers.ofString(create,StandardCharsets.UTF_16));
    assertThat(http.send(make.build(),HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(201);
    assertThat(sendAs("PROPFIND",book,"",aliceAuth,"Depth","0").body()).contains("Niño 雪");
    assertThat(sendAs("PROPFIND",book,"",aliceAuth,"Depth","infinity").body()).contains("propfind-finite-depth");
    String slashless=book.substring(0,book.length()-1);
    var canonical=sendAs("PROPFIND",slashless,"",aliceAuth,"Depth","0");
    assertThat(canonical.headers().firstValue("Content-Location")).hasValue("https://calendar.example/team/dav"+book);
    assertThat(sendAs("GET",book+"x".repeat(4100),"",aliceAuth).statusCode()).isEqualTo(414);
    var card=contact("class-three");
    var made=sendAs("PUT",item,card,aliceAuth,"If-None-Match","*");
    assertThat(made.statusCode()).isEqualTo(201);
    var tag=made.headers().firstValue("ETag").orElseThrow();
    String update="<propertyupdate xmlns='DAV:' xmlns:t='urn:example' xml:lang='es'><set><prop>"
        +"<displayname>Mi contacto</displayname><t:extra t:key='uno'>  uno <t:b/> dos  </t:extra>"
        +"</prop></set></propertyupdate>";
    for(String invalid:badText){
      var malformed=update.replace("</prop>",invalid+"</prop>");
      assertThat(sendAs("PROPPATCH",book,malformed,aliceAuth).statusCode()).isEqualTo(400);
      assertThat(sendAs("PROPFIND",book,"",aliceAuth,"Depth","0").body()).contains("Niño 雪")
          .doesNotContain("Mi contacto","urn:example");
    }
    var patch=request(item,aliceAuth).header("Content-Type","text/xml; charset=UTF-16BE")
        .method("PROPPATCH",HttpRequest.BodyPublishers.ofString(update,StandardCharsets.UTF_16BE));
    assertThat(http.send(patch.build(),HttpResponse.BodyHandlers.ofString()).body()).contains("200 OK");
    for (String target:List.of(item,"/principals/"+alice+"/"))
      assertThat(sendAs("PROPFIND",target,"",aliceAuth,"Depth","infinity").statusCode()).as(target).isEqualTo(207);
    var get=sendAs("GET",item,"",aliceAuth);
    String lastModified=get.headers().firstValue("Last-Modified").orElseThrow();
    assertThat(lastModified).matches("[A-Z][a-z]{2}, [0-9]{2} [A-Z][a-z]{2} [0-9]{4} [0-9]{2}:[0-9]{2}:[0-9]{2} GMT");
    assertThat(get.headers().firstValue("ETag")).hasValue(tag);
    var details=sendAs("PROPFIND",item,"<propfind xmlns='DAV:'><allprop/><include><owner/><source/></include></propfind>",
        aliceAuth,"Depth","0");
    assertThat(details.statusCode()).isEqualTo(207);
    assertThat(details.body()).contains("Mi contacto","xml:lang=\"es\"","urn:example","  uno "," dos  ",
        lastModified,"getcontenttype","owner","404 Not Found");
    var xml=org.busystack.dav.protocol.DavXml.parse(details.body().getBytes(StandardCharsets.UTF_8));
    var props=single(children(single(xml,"response"),"propstat").getFirst(),"prop");
    assertThat(single(props,"getcontentlength").getTextContent()).isEqualTo(Integer.toString(card.getBytes(StandardCharsets.UTF_8).length));
    assertThat(single(props,"getcontenttype").getTextContent()).contains("text/vcard","version=4.0","charset=UTF-8");
    var extra=(Element)props.getElementsByTagNameNS("urn:example","extra").item(0);
    assertThat(extra.getAttributeNS("urn:example","key")).isEqualTo("uno");
    assertThat(extra.getTextContent()).isEqualTo("  uno  dos  ");
    String base="https://calendar.example/team/dav",relative="/team/dav";
    String multi="<c:addressbook-multiget xmlns='DAV:' xmlns:c='"+Contact.NS+"'><prop><getetag/></prop>"
        +"<href>"+relative+item+"</href><href>"+relative+book+"missing</href>"
        +"<href>"+base+item+"</href><href>"+base+book+"missing</href>"
        +"<href>https://outside.invalid/not-here</href></c:addressbook-multiget>";
    var response=sendAs("REPORT",book,multi,aliceAuth,"Depth","0");
    var responses=org.busystack.dav.protocol.DavXml.parse(response.body().getBytes(StandardCharsets.UTF_8));
    assertThat(children(responses,"response")).extracting(e->single(e,"href").getTextContent())
        .containsExactly(base+item,base+book+"missing","https://outside.invalid/not-here");
    createBook(dest);
    var destination=relative+dest+"new.vcf";
    var condition="<"+relative+item+"> (["+tag+"])";
    assertThat(sendAs("COPY",item,"",aliceAuth,"Destination",relative+dest+"x".repeat(4100))
        .statusCode()).isEqualTo(403);
    assertThat(sendAs("COPY",item,"<propertybehavior xmlns='DAV:'/>",aliceAuth,"Destination",destination)
        .statusCode()).isEqualTo(415);
    assertThat(sendAs("COPY",item,"",aliceAuth,"Destination",destination,"If",condition,"Depth","1").statusCode()).isEqualTo(201);
    assertThat(sendAs("MOVE",dest+"new.vcf","",aliceAuth,"Destination",base+dest+"renamed.vcf","Depth","0").statusCode()).isEqualTo(201);
    assertThat(sendAs("PROPFIND",dest+"renamed.vcf","",aliceAuth,"Depth","0").body())
        .contains("Mi contacto","xml:lang=\"es\"","  uno "," dos  ");
    assertThat(sendAs("GET",dest+"renamed.vcf","",aliceAuth).body()).isEqualTo(card);
    assertThat(sendAs("GET",dest+"new.vcf","",aliceAuth).statusCode()).isEqualTo(404);
  }

  @Autowired org.busystack.dav.security.DigestCredentials digests;

  private HttpResponse<String> anonymousOptions(String address) throws Exception {
    var builder=HttpRequest.newBuilder(URI.create(address)).method("OPTIONS",HttpRequest.BodyPublishers.noBody());
    return http.send(builder.build(),HttpResponse.BodyHandlers.ofString());
  }

  private String digestOptions(String address,org.busystack.dav.security.DigestCredentials.Issued issued)
      throws Exception {
    var store=org.busystack.dav.testing.TestTls.instance().keyStore();
    var ca=java.nio.file.Path.of(URI.create(store)).resolveSibling("ca.pem");
    var process=new ProcessBuilder("curl","-q","--digest","--request","OPTIONS","--cacert",ca.toString(),
        "--config","-","--max-time","30","--silent","--output","/dev/null",
        "--write-out","%{http_code} %{header_json}",address).start();
    try(var input=process.getOutputStream()){
      input.write(("user = \""+issued.login()+":"+issued.secret()+"\"\n").getBytes(StandardCharsets.US_ASCII));
    }
    var reply=new String(process.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
    assertThat(process.waitFor()).isZero();
    return reply;
  }

  @Test void classThreeDiscoveryUsesDistinctRevocableBasicAndDigestCredentials() throws Exception {
    var path=home+"auth/";
    createBook(path);
    String address="https://127.0.0.1:"+port+"/team/dav"+path;
    var anonymous=anonymousOptions(address);
    assertThat(anonymous.statusCode()).isEqualTo(401);
    assertThat(anonymous.headers().allValues("WWW-Authenticate"))
        .anyMatch(h->h.startsWith("Digest ") && h.contains("algorithm=SHA-256"))
        .noneMatch(h->h.contains("MD5"));
    var issued=digests.issue(alice,"test digest",Instant.now().plusSeconds(600));
    String reply=digestOptions(address,issued);
    assertThat(reply.substring(0,3)).isEqualTo("200");
    var headers=tools.jackson.databind.json.JsonMapper.builder().build().readTree(reply.substring(4));
    var basic=sendAs("OPTIONS",path,"",aliceAuth);
    var dav=basic.headers().firstValue("DAV").orElseThrow();
    assertThat(dav.split(",\\s*")).contains("1","3","access-control","addressbook","sync-collection");
    assertThat(headers.get("dav").get(0).asString()).isEqualTo(dav);
    assertThat(sendAs("OPTIONS",path,"",basic(issued.login(),issued.secret())).statusCode()).isEqualTo(401);
    jdbc.update("UPDATE public.dav_credentials SET revoked_at=now() WHERE id=?",issued.id());
    assertThat(digestOptions(address,issued).substring(0,3)).isEqualTo("401");
    assertThat(sendAs("OPTIONS",path,"",aliceAuth).statusCode()).isEqualTo(200);
  }
}
