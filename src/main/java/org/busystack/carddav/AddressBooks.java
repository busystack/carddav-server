package org.busystack.carddav;

import static org.busystack.carddav.Contact.NS;
import static org.busystack.carddav.Contact.card;
import static org.busystack.dav.protocol.DavXml.*;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import javax.xml.namespace.QName;
import org.busystack.dav.config.DeploymentProperties;
import org.busystack.dav.account.AccountService;
import org.busystack.dav.security.CurrentClient;
import org.springframework.security.oauth2.server.resource.introspection.OpaqueTokenIntrospector;
import org.busystack.dav.http.*;
import org.busystack.dav.identity.PrincipalDirectory;
import org.busystack.dav.protocol.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.RequestMapping;
import org.w3c.dom.Element;

@Controller
class AddressBooks {
  private final DeploymentProperties deployment;
  private final JdbcTemplate db;
  private final TransactionTemplate transactions;
  private final AccountService accounts;
  private final OpaqueTokenIntrospector introspector;
  private static final Set<String> WRITES = Set.of("MKCOL","PUT","DELETE","PROPPATCH","ACL","COPY","MOVE");
  private final AddressAccess access;

  AddressBooks(DeploymentProperties deployment, JdbcTemplate db, TransactionTemplate transactions,
      AccountService accounts, OpaqueTokenIntrospector introspector) {
    this.accounts=accounts;
    this.introspector=introspector;
    this.deployment=deployment;
    this.db=db;
    this.transactions=transactions;
    this.access=new AddressAccess(db,deployment);
  }

  record Book(UUID id, String name, String display, long revision, byte[] dead,
      AddressAccess.Rights rights,UUID epoch,long lower) {
    String prefix(){return "urn:busystack:carddav:"+id+":"+(epoch==null?"":epoch+":");}
    String token() { return prefix()+revision; }
  }
  record Entry(UUID id, String name, byte[] content, String version, String etag, Instant modified, byte[] dead) {}
  record Reply(int status, byte[] body, String type, String etag, Instant modified) {
    Reply(int status,byte[] body,String type,String etag){this(status,body,type,etag,null);}
    Reply(int status) { this(status,new byte[0],null,null); }
    Reply(int status, Element element) { this(status,bytes(element.getOwnerDocument()),"application/xml;charset=UTF-8",null); }
  }

  @RequestMapping("/.well-known/carddav")
  void discover(HttpServletResponse response) {
    response.setStatus(308);
    response.setHeader("Location",deployment.davRoot());
  }

  // Explicit mapping prevents MVC's synthetic OPTIONS response from hiding DAV capabilities.
  @RequestMapping(value="/dav/**",method=org.springframework.web.bind.annotation.RequestMethod.OPTIONS)
  void options(HttpServletRequest request,HttpServletResponse response,Authentication auth)throws IOException {
    handle(request,response,auth);
  }

  @RequestMapping("/dav/**")
  void handle(HttpServletRequest request,HttpServletResponse response,Authentication authentication)
      throws IOException {
    UUID owner=UUID.fromString(authentication.getName());
    Reply result;
    try {
      if (request.getRequestURI().length()>4096) throw new DavException(414,null);
      var path=parts(request.getRequestURI());
      byte[] body=request.getInputStream().readNBytes(MAX_REQUEST+1);
      if (body.length>MAX_REQUEST) {
        if ("PUT".equals(request.getMethod())) throw new DavException(403,card("max-resource-size"));
        throw new DavException(413,null);
      }
      result=transactions.execute(status -> {
        var reply=dispatch(request,owner,path,body);
        // Recheck the authenticated actor after any upload or lock wait. An exception
        // here rolls back content, dead properties, ACLs, indexes and history together.
        if(WRITES.contains(request.getMethod()) && reply.status()<300 &&
            (!accounts.isClientAccessCurrent(owner) || !CurrentClient.current(authentication,owner,db,introspector)))
          throw new DavException(403,null);
        return reply;
      });
    } catch (DavException failure) {
      if (failure.condition()==null) result=new Reply(failure.status());
      else if(failure.requiredPrivilege()!=null)
        result=new Reply(failure.status(),DavErrors.append(document(),failure.condition(),failure.failingHref(),failure.requiredPrivilege()));
      else {
        var error=add(document(),d("error"));
        var element=add(error,failure.condition());
        if (failure.failingHref()!=null) text(element,d("href"),failure.failingHref());
        result=new Reply(failure.status(),error);
      }
    }
    response.setStatus(result.status());
    if (result.status()>=200 && result.status()<300 && !request.getRequestURI().endsWith("/")) {
      var target=parts(request.getRequestURI());
      if (target.isEmpty() || target.size()<=3 && target.getFirst().equals("addressbooks")
          || target.equals(List.of("principals")))
        response.setHeader("Content-Location",deployment.publicBaseUrl().resolve(request.getRequestURI()+"/").toASCIIString());
    }
    if (result.status()==405 || request.getMethod().equals("OPTIONS") && result.status()==200) {
      var path=parts(request.getRequestURI());
      boolean book=path.size()==3 && path.getFirst().equals("addressbooks");
      boolean member=path.size()==4 && path.getFirst().equals("addressbooks");
      String allow="OPTIONS, PROPFIND, REPORT";
      if (book || member) allow+=", PROPPATCH, COPY, MOVE, DELETE";
      if (book) allow+=", ACL";
      if (member) allow+=", GET, HEAD, PUT";
      response.setHeader("Allow",allow);
      if (request.getMethod().equals("OPTIONS")) {
        // RFC 3744 §7.2 applies to the entire DAV namespace. Allow remains resource-specific.
        String dav="1, 3, addressbook, extended-mkcol, access-control";
        if (book) dav+=", sync-collection";
        response.setHeader("DAV",dav);
      }
    }
    if (request.getMethod().equals("GET")||request.getMethod().equals("HEAD"))response.setHeader("Vary","Accept");
    if (result.type()!=null) response.setContentType(result.type());
    if (result.modified()!=null) response.setHeader("Last-Modified",HttpDateValues.format(result.modified()));
    if (result.etag()!=null) response.setHeader("ETag",result.etag());
    if (result.status()!=204 && result.status()!=304) {
      response.setContentLengthLong(result.body().length);
      if (!request.getMethod().equals("HEAD")) response.getOutputStream().write(result.body());
    }
  }

  private List<String> parts(String href) {
    String path=DavUris.rawPath(href,deployment.publicBaseUrl());
    String prefix=URI.create(deployment.davRoot()).getRawPath();
    if (path.equals(prefix.substring(0,prefix.length()-1)) || path.equals(prefix)) return List.of();
    if (!path.startsWith(prefix) || path.length()>4096) throw new DavException(403,null);
    String rest=path.substring(prefix.length());
    if (rest.endsWith("/")) rest=rest.substring(0,rest.length()-1);
    var parts=Arrays.stream(rest.split("/",-1)).map(DavUris::decode).toList();
    if (parts.stream().anyMatch(p -> p.isBlank() || p.getBytes(StandardCharsets.UTF_8).length>255))
      throw new DavException(400,null);
    return parts;
  }

  private String booksRoot(){return deployment.davRoot()+"addressbooks/";}
  private String home(UUID owner) {return booksRoot()+owner+"/";}
  private String principal(UUID owner) {return deployment.davRoot()+"principals/"+owner+"/";}
  private String url(Book book) {return home(book.rights.owner())+DavUris.encode(book.name())+"/";}

  private org.springframework.jdbc.core.RowMapper<Book> books(UUID actor) {
    return (rs,index)->{
      var id=rs.getObject("id",UUID.class);
      return new Book(id,rs.getString("name"),rs.getString("display_name"),rs.getLong("revision"),
          rs.getBytes("dead"),access.rights(actor,id,rs.getObject("owner_id",UUID.class)),
          rs.getObject("access_epoch",UUID.class),rs.getLong("access_revision"));
    };
  }
  private static UUID namespace(List<String> path) {
    if(path.size()<2||!path.getFirst().equals("addressbooks"))throw new DavException(404,null);
    try{
      UUID id=UUID.fromString(path.get(1));
      if(!id.toString().equals(path.get(1)))throw new IllegalArgumentException();
      return id;
    }catch(IllegalArgumentException invalid){throw new DavException(404,null);}
  }
  private Entry entry(ResultSet rs,int row) throws SQLException {
    return new Entry(rs.getObject("id",UUID.class),rs.getString("name"),rs.getBytes("content"),
        rs.getString("version"),rs.getString("etag"),rs.getTimestamp("modified_at").toInstant(),rs.getBytes("dead"));
  }
  private Entry find(UUID book,String name) {
    var result=db.query("SELECT * FROM public.address_objects WHERE book_id=? AND name=?",this::entry,book,name);
    return result.isEmpty()?null:result.getFirst();
  }

  // Take locks for all tagged resources before testing any list. Account rows
  // serialize absent-book creation, book rows serialize absent-member creation.
  private List<Book> lockBooks(UUID actor,Set<List<String>> scope,boolean lockNamespaces) {
    var owners=new LinkedHashSet<UUID>();
    owners.add(actor);
    List<Object> keys=new ArrayList<>();
    for (var book:scope) {
      UUID id=namespace(book);
      owners.add(id);
      keys.add(id);
      keys.add(book.get(2));
    }
    String accountsSql="SELECT id FROM public.accounts WHERE enabled AND id IN ("+
        String.join(",",Collections.nCopies(owners.size(),"?"))+") ORDER BY id "+
        (lockNamespaces?"FOR NO KEY UPDATE":"FOR SHARE");
    var enabled=db.queryForList(accountsSql,UUID.class,owners.toArray());
    if(!enabled.contains(actor))throw new DavException(403,null);
    String query="SELECT * FROM public.address_books WHERE (owner_id,name) IN ("+
        String.join(",",Collections.nCopies(scope.size(),"(?,?)"))+") ORDER BY id FOR UPDATE";
    return db.query(query,books(actor),keys.toArray()).stream()
        .filter(book->enabled.contains(book.rights.owner())).toList();
  }

  private void checkIf(DavIf condition,List<Book> locked) {
    if(condition!=null && !condition.matchesStates(parts -> {
      if(parts.size()>=3 && parts.getFirst().equals("addressbooks")) {
        for (var target:locked) {
          if(!target.rights.read() || !target.name().equals(parts.get(2))||!target.rights.owner().toString().equals(parts.get(1))) continue;
          if(parts.size()==3)return DavIf.ResourceState.of(null,target.token());
          if(parts.size()==4){
            var other=find(target.id(),parts.getLast());
            if(other!=null)return DavIf.ResourceState.of(other.etag(),null);
          }
        }
      }
      return DavIf.ResourceState.ABSENT;
    })) throw new DavException(412,null);
  }

  private static Element requestXml(HttpServletRequest r,byte[] body) {
    String type=r.getContentType();
    if (type!=null && !Set.of("application/xml","text/xml").contains(type.split(";",2)[0].trim().toLowerCase(Locale.ROOT)))
      throw new DavException(415,null);
    return parse(body,type);
  }

  // RFC 4918 §17. Extensions may appear in commands and arbitrary dead
  // properties, but these two defined text properties allow no child elements.
  // Check each set in order, including values overwritten by a later set.
  private static void validateTextProperties(Element root){
    for(var set:children(root,DAV,"set"))
      for(var prop:children(set,DAV,"prop"))
        for(var value:children(prop))
          if ((is(value,DAV,"displayname") || is(value,NS,"addressbook-description"))
              && !children(value).isEmpty()) throw new DavException(400,null);
  }

  private DavIf condition(HttpServletRequest r,Set<List<String>> scope){
    var headers=Collections.list(r.getHeaders("If"));
    if(headers.size()>1) throw new DavException(400,null);
    return headers.isEmpty()?null:DavIf.parse(headers.getFirst(),r.getRequestURI(),href->{
      var key=parts(href);
      if ((key.size()==3||key.size()==4) && key.getFirst().equals("addressbooks")) {
        namespace(key);
        scope.add(key.subList(0,3));
      }
      return key;
    });
  }

  private void namespaceConditions(HttpServletRequest r,UUID actor){
    var scope=new LinkedHashSet<List<String>>();
    var expression=condition(r,scope);
    HttpConditions.write(r).check(null,true);
    checkIf(expression,scope.isEmpty()?List.of():lockBooks(actor,scope,true));
  }

  private Reply dispatch(HttpServletRequest r,UUID owner,List<String> path,byte[] body) {
    String method=r.getMethod();
    if(body.length>0 && Set.of("GET","HEAD","DELETE","COPY","MOVE","OPTIONS").contains(method))
      throw new DavException(415,null);
    if(!path.isEmpty()&&path.getFirst().equals("principals"))return principals(r,body,owner);
    if (path.isEmpty() || path.equals(List.of("addressbooks")) || path.equals(List.of("addressbooks",owner.toString()))) {
      namespaceConditions(r,owner);
      if(method.equals("OPTIONS"))return new Reply(200);
      if(method.equals("REPORT"))return directoryReport(r,owner,path,null,null,requestXml(r,body));
      if (!method.equals("PROPFIND")) throw new DavException(405,null);
      return properties(r,body,owner,path,null,null);
    }
    if (path.size()<3) throw new DavException(404,null);
    UUID sourceOwner=namespace(path);
    if(method.equals("MKCOL")&&!sourceOwner.equals(owner))throw new DavException(404,null);
    if (path.size()>4 || path.size()==4 && method.equals("MKCOL"))
      throw new DavException(403,card("addressbook-collection-location-ok"));
    String name=path.get(2);
    boolean transfer=method.equals("COPY")||method.equals("MOVE");
    var destination=transfer?destination(r,path):path;
    var targetOwner=namespace(destination);
    if (transfer && path.size()==3 && !targetOwner.equals(owner))
      throw new DavException(403,card("addressbook-collection-location-ok"));
    var scope=new LinkedHashSet<List<String>>();
    scope.add(path.subList(0,3));
    scope.add(destination.subList(0,3));
    // Gather tagged resources to establish a canonical lock order. Even a
    // malformed condition cannot preempt the target authorization checks.
    DavIf condition=null;
    DavException invalidCondition=null;
    try { condition=condition(r,scope); }
    catch (DavException failure) { invalidCondition=failure; }
    var locked=lockBooks(owner,scope,method.equals("MKCOL") || transfer && path.size()==3 || condition!=null);
    var rows=locked.stream().filter(b->b.rights.owner().equals(sourceOwner)&&b.name().equals(name)).toList();
    if (method.equals("MKCOL")) {
      if (!rows.isEmpty()) throw new DavException(405,d("resource-must-be-null"));
      if(invalidCondition!=null)throw invalidCondition;
      HttpConditions.write(r).check(null);
      checkIf(condition,locked);
      var mkcol=ExtendedMkcol.read(body,r.getContentType(),Set.of(d("collection"),card("addressbook")),
          key->protectedName(key,false));
      if(mkcol.failure()!=null)return new Reply(403,mkcol.failure());
      if(body.length>0)validateTextProperties(requestXml(r,body));
      var dead=new LinkedHashMap<>(mkcol.values());
      var displayBytes=dead.get(d("displayname"));
      var display=displayBytes==null?null:parse(displayBytes);
      if(db.update("INSERT INTO public.address_books(owner_id,name,display_name,dead) VALUES (?,?,?,?) ON CONFLICT DO NOTHING",
          owner,name,display==null?name:scalarText(display),PropertyUpdate.encode(dead))!=1) throw new DavException(405,d("resource-must-be-null"));
      return new Reply(201);
    }
    if(rows.isEmpty()) {
      if (method.equals("PUT") && path.size()==4 && sourceOwner.equals(owner)) throw new DavException(409,null);
      throw new DavException(404,null);
    }
    Book book=rows.getFirst();
    book.rights.requireRead();
    boolean member=path.size()==4;
    if(transfer&&member){
      var target=locked.stream().filter(b->b.rights.owner().equals(targetOwner)&&b.name().equals(destination.get(2)))
          .findFirst().orElseThrow(()->new DavException(targetOwner.equals(owner)?409:404,null));
      target.rights.requireWrite(url(target));
    }
    if(method.equals("ACL")||!member&&(method.equals("DELETE")||method.equals("MOVE"))){
      if(!book.rights.administrator()||member)throw DavAcl.denied(url(book),method.equals("ACL")?"write-acl":"unbind");
    }
    if(Set.of("PUT","PROPPATCH","MOVE","DELETE").contains(method))book.rights.requireWrite(url(book));
    if(member && r.getRequestURI().endsWith("/")) throw new DavException(409,null);
    Entry existing=member?find(book.id(),path.getLast()):null;
    if (method.equals("DELETE") && !member && r.getHeader("Depth")!=null &&
        (Collections.list(r.getHeaders("Depth")).size()!=1 || !r.getHeader("Depth").equals("infinity")))
      throw new DavException(400,null);
    if(member && existing==null && !method.equals("PUT"))throw new DavException(404,null);
    if(invalidCondition!=null)throw invalidCondition;
    if(!method.equals("GET")&&!method.equals("HEAD"))
      HttpConditions.write(r).check(existing==null?null:existing.etag(),!member||existing!=null,
          existing==null?null:existing.modified());
    checkIf(condition,locked);
    if(method.equals("OPTIONS"))return new Reply(200);
    if(method.equals("PROPFIND"))return properties(r,body,owner,path,book,existing);
    if(method.equals("REPORT")){
      var query=requestXml(r,body);
      if(PrincipalDirectory.handles(query)||is(query,DAV,"expand-property"))
        return directoryReport(r,owner,path,book,existing,query);
      if(is(query,DAV,"sync-collection") && r.getHeader("Depth")!=null &&
          (!r.getHeader("Depth").equals("0")||Collections.list(r.getHeaders("Depth")).size()!=1))
        throw new DavException(400,null);
      String depth = r.getHeader("Depth");
      if (is(query, NS, "addressbook-query") || is(query, NS, "addressbook-multiget")) {
        if (Collections.list(r.getHeaders("Depth")).size() != 1
            || !Set.of("0", "1", "infinity").contains(depth)
            || is(query, NS, "addressbook-multiget") && !depth.equals("0"))
          throw new DavException(400, null);
        ContactQuery.validateReport(query);
      }
      return report(owner,book,existing,query,depth);
    }
    if(method.equals("ACL")){
      access.replace(owner,book.id(),requestXml(r,body),directory(owner));
      return new Reply(200);
    }
    if(method.equals("PROPPATCH")){
      var request=requestXml(r,body);
      validateTextProperties(request);
      var update=PropertyUpdate.parseRequest(request,key->protectedName(key,member));
      if(update.accepted()){
        var saved=PropertyUpdate.encode(update.apply(PropertyUpdate.decode(member?existing.dead():book.dead())));
        if(member){
          db.update("UPDATE public.address_objects SET dead=? WHERE id=?",saved,existing.id());
          change(book,existing.name(),existing.content(),existing.version(),existing.etag());
        }else db.update("UPDATE public.address_books SET dead=? WHERE id=?",saved,book.id());
      }
      return new Reply(207,update.response(url(book)+(member?DavUris.encode(existing.name()):"")),
          "application/xml;charset=UTF-8",null);
    }
    if(transfer){
      if(!member)return transferBook(r,owner,book,destination,locked);
      var target=locked.stream().filter(b->b.rights.owner().equals(targetOwner)&&b.name().equals(destination.get(2))).findFirst()
          .orElseThrow(()->new DavException(409,null));
      var previous=find(target.id(),destination.getLast());
      if(previous!=null&&"F".equals(r.getHeader("Overwrite")))throw new DavException(412,null);
      if(method.equals("MOVE")){
        // Removing the source first permits an in-book rename. A UID rejection rolls
        // back both this delete and its tombstone with the destination transaction.
        db.update("DELETE FROM public.address_objects WHERE id=?",existing.id());
        change(book,existing.name(),null,null,null);
      }
      return put(owner,target,destination.getLast(),previous,existing.content(),existing.dead(),null);
    }
    if(method.equals("DELETE")){
      if(member){
        db.update("DELETE FROM public.address_objects WHERE id=?",existing.id());
        change(book,existing.name(),null,null,null);
      } else db.update("DELETE FROM public.address_books WHERE id=?",book.id());
      return new Reply(204);
    }
    if(!member)throw new DavException(405,null);
    if(method.equals("PUT")) {
      if (r.getHeader("Content-Range")!=null) throw new DavException(400,null);
      if (r.getHeader("Content-Encoding")!=null && !"identity".equalsIgnoreCase(r.getHeader("Content-Encoding")))
        throw new DavException(415,null);
      if(r.getContentType()!=null&&!r.getContentType().split(";",2)[0].trim().equalsIgnoreCase("text/vcard"))
        throw new DavException(403,card("supported-address-data"));
      return put(owner,book,path.getLast(),existing,body,existing==null?null:existing.dead(),r.getContentType());
    }
    if(method.equals("GET")||method.equals("HEAD")){
      String version=ContactQuery.negotiate(Collections.list(r.getHeaders("Accept")),existing.version());
      byte[] content=existing.content();
      String tag=existing.etag();
      if(!version.equals(existing.version())){
        content=ContactQuery.convert(content,version);
        tag=ContactQuery.tag(content);
      }
      if(HttpConditions.notModified(r,tag,HttpDateValues.seconds(existing.modified())))
        return new Reply(304,new byte[0],null,tag,existing.modified());
      return new Reply(200,content,"text/vcard;charset=UTF-8;version="+version,tag,existing.modified());
    }
    throw new DavException(405,null);
  }

  // A bulk INSERT SELECT or rename must not bypass admission applied to a
  // single-card transfer. Check legacy content before replacing the destination.
  private Element transferFailures(Book source) {
    var failures=add(document(),d("multistatus"));
    db.query("SELECT name,uid,content,version FROM public.address_objects WHERE book_id=? ORDER BY name",
        ps->{ps.setObject(1,source.id());ps.setFetchSize(8);},
        (org.springframework.jdbc.core.RowCallbackHandler)rs->{
          try {
            Contact contact=Contact.parse(rs.getBytes("content"));
            VCardRules.admit(contact,null);
            if (!contact.uid().equals(rs.getString("uid")) || !contact.version().equals(rs.getString("version")))
              throw Contact.invalid();
          } catch (DavException invalid) {
            if (invalid.status()!=403 || invalid.condition()==null) throw invalid;
            var response=add(failures,d("response"));
            text(response,d("href"),url(source)+DavUris.encode(rs.getString("name")));
            text(response,d("status"),"HTTP/1.1 403 Forbidden");
            add(add(response,d("error")),invalid.condition());
          }
        });
    return failures;
  }

  private Reply transferBook(HttpServletRequest request, UUID actor, Book source,
      List<String> destination, List<Book> locked) {
    boolean move = "MOVE".equals(request.getMethod());
    if (move && !source.rights.administrator()) throw DavAcl.denied(url(source), "unbind");
    String name = destination.getLast();
    Book previous = locked.stream().filter(book -> book.name().equals(name)
        && book.rights.owner().equals(actor)).findFirst().orElse(null);
    if (previous != null && "F".equals(request.getHeader("Overwrite"))) throw new DavException(412, null);
    if (!"0".equals(request.getHeader("Depth"))) {
      var failures=transferFailures(source);
      if (failures.hasChildNodes()) return new Reply(207,failures);
    }
    if (previous != null) {
      db.update("DELETE FROM public.address_books WHERE id=?", previous.id());
    }
    if (move) {
      // Rename in the same owner's namespace. Keep grants, account bindings and history.
      db.update("UPDATE public.address_books SET name=? WHERE id=?", name, source.id());
    } else {
      // RFC 3744 §7.4. Create a new ACL as for MKCOL. The new collection
      // has its own sync history and the copy contains no deleted members.
      UUID copy = db.queryForObject("""
          INSERT INTO public.address_books(owner_id,name,display_name,dead)
          VALUES (?,?,?,?) RETURNING id
          """, UUID.class, actor, name, source.display(), source.dead());
      if (!"0".equals(request.getHeader("Depth"))) {
        int size = db.update("""
            INSERT INTO public.address_objects(book_id,name,uid,content,version,etag,dead)
            SELECT ?,name,uid,content,version,chr(34)||gen_random_uuid()::text||chr(34),dead
            FROM public.address_objects WHERE book_id=?
            """, copy, source.id());
        db.update("""
            INSERT INTO public.contact_values(card_id,ordinal,property,value)
            SELECT dest.id,val.ordinal,val.property,val.value
            FROM public.address_objects orig
            JOIN public.contact_values val ON val.card_id=orig.id
            JOIN public.address_objects dest ON dest.book_id=? AND dest.name=orig.name
            WHERE orig.book_id=?
            """, copy, source.id());
        db.update("""
            INSERT INTO public.contact_changes(book_id,revision,name,content,version,etag,modified_at,dead)
            SELECT book_id,row_number() OVER (ORDER BY name),name,content,version,etag,modified_at,dead
            FROM public.address_objects WHERE book_id=?
            """, copy);
        db.update("UPDATE public.address_books SET revision=? WHERE id=?", size, copy);
      }
    }
    return new Reply(previous == null ? 201 : 204);
  }

  private List<String> destination(HttpServletRequest r,List<String> source) {
    if(Collections.list(r.getHeaders("Destination")).size()!=1
        || Collections.list(r.getHeaders("Overwrite")).size()>1
        || Collections.list(r.getHeaders("Depth")).size()>1)throw new DavException(400,null);
    String href=r.getHeader("Destination"), depth=r.getHeader("Depth"), overwrite=r.getHeader("Overwrite");
    if(overwrite!=null&&!overwrite.equals("T")&&!overwrite.equals("F"))throw new DavException(400,null);
    if(source.size()==3&&depth!=null&&!depth.equals("infinity")&&!(depth.equals("0")&&r.getMethod().equals("COPY")))
      throw new DavException(400,null);
    var target=parts(href);
    if(target.equals(source))throw new DavException(403,null);
    if(target.size()!=source.size()||source.size()==4&&href.endsWith("/")||!target.getFirst().equals("addressbooks"))
      throw new DavException(403,card("addressbook-collection-location-ok"));
    return target;
  }

  private static boolean protectedName(QName key,boolean member){
    if(key.equals(d("displayname")))return false;
    if(!member&&key.equals(card("addressbook-description")))return false;
    return DAV.equals(key.getNamespaceURI())||NS.equals(key.getNamespaceURI());
  }

  private Reply put(UUID owner,Book book,String name,Entry existing,byte[] bytes,byte[] dead,String media){
    var card=Contact.parse(bytes);
    VCardRules.admit(card,media);
    var collisions=db.queryForList("SELECT name FROM public.address_objects WHERE book_id=? AND ((uid=? AND name<>?) OR (name=? AND uid<>?))",
        String.class,book.id(),card.uid(),name,name,card.uid());
    if (!collisions.isEmpty()) throw new DavException(403,card("no-uid-conflict"),
        url(book)+DavUris.encode(collisions.getFirst()),null);
    UUID id=existing==null?UUID.randomUUID():existing.id();
    String tag="\""+UUID.randomUUID()+"\"";
    if (existing==null) db.update("INSERT INTO public.address_objects(id,book_id,name,uid,content,version,etag) VALUES (?,?,?,?,?,?,?)",
        id,book.id(),name,card.uid(),bytes,card.version(),tag);
    else db.update("UPDATE public.address_objects SET content=?,version=?,etag=?,modified_at=clock_timestamp() WHERE id=?",
        bytes,card.version(),tag,id);
    db.update("UPDATE public.address_objects SET dead=? WHERE id=?",dead,id);
    db.update("DELETE FROM public.contact_values WHERE card_id=?",id);
    List<Object[]> indexed=new ArrayList<>();
    for (var field:card.fields()) indexed.add(new Object[]{id,indexed.size(),field.name(),field.value()});
    db.batchUpdate("INSERT INTO public.contact_values(card_id,ordinal,property,value) VALUES (?,?,?,?)",indexed);
    change(book,name,bytes,card.version(),tag);
    return new Reply(existing==null?201:204,new byte[0],null,tag);
  }

  private void change(Book book,String name,byte[] body,String version,String etag){
    Long revision=db.queryForObject("UPDATE public.address_books SET revision=revision+1 WHERE id=? RETURNING revision",Long.class,book.id());
    db.update("""
        INSERT INTO public.contact_changes(book_id,revision,name,content,version,etag,modified_at,dead)
        VALUES (?,?,?,?,?,?,(SELECT modified_at FROM public.address_objects WHERE book_id=? AND name=?),
            (SELECT dead FROM public.address_objects WHERE book_id=? AND name=?))
        """,book.id(),revision,name,body,version,etag,book.id(),name,book.id(),name);
  }


  private PrincipalDirectory directory(UUID actor) {
    return new PrincipalDirectory(db,actor,deployment.davRoot()+"principals/",access.visible(actor),
        id->id.equals(actor)?Map.of(card("addressbook-home-set"),home(id)):Map.of());
  }

  private Reply principals(HttpServletRequest req,byte[] body,UUID actor) {
    var directory=directory(actor);
    UUID id=directory.target(req.getRequestURI());
    namespaceConditions(req,actor);
    if(req.getMethod().equals("OPTIONS"))return new Reply(200);
    var depth=Collections.list(req.getHeaders("Depth"));
    if(req.getMethod().equals("PROPFIND")){
      if(id==null && (depth.size()!=1||!Set.of("0","1").contains(depth.getFirst())))
        throw new DavException(403,d("propfind-finite-depth"));
      var request=propfind(req,body);
      var response=add(document(),d("multistatus"));
      directory.describe(response,id,request,id==null?ExpandProperty.depth(depth):0);
      return new Reply(207,response);
    }
    if(!req.getMethod().equals("REPORT"))throw new DavException(405,null);
    var selection=requestXml(req,body);
    var result=directory.report(selection,depth,true,id,Set.of(id==null?actor:id),
        (parent,href,props)->resolveReference(parent,actor,directory,href,props));
    return new Reply(result.status(),result.body());
  }

  List<Book> visibleBooks(UUID owner) {
    return db.query("""
            SELECT b.* FROM public.address_books b JOIN public.accounts o ON o.id=b.owner_id AND o.enabled
            WHERE b.owner_id=? OR EXISTS
             (SELECT FROM public.address_effective_access a WHERE a.account_id=? AND a.book_id=b.id)
            ORDER BY b.name,b.owner_id
            """,books(owner),owner,owner);
  }

  // Cross-resource reports discover books without locking every referenced
  // target. Check the authorization epoch in the very statement reading the
  // cards. A revoked grant must not reveal even the name or validator of a
  // new contact published after the initial visibility decision.
  void visitCards(Book book,String member,java.util.function.Consumer<Entry> visit) {
    book.rights.requireRead();
    String sql="""
        SELECT o.* FROM public.address_objects o JOIN public.address_books b ON b.id=o.book_id
        WHERE b.id=? AND b.access_epoch IS NOT DISTINCT FROM ?
        """+(member==null?" ORDER BY o.name":" AND o.name=?");
    db.query(sql,ps->{
      ps.setObject(1,book.id());
      ps.setObject(2,book.epoch());
      if(member!=null)ps.setString(3,member);
      ps.setFetchSize(8);
    },(org.springframework.jdbc.core.RowCallbackHandler)rs->visit.accept(entry(rs,0)));
  }

  private void matchCards(PrincipalDirectory.MemberMatch match,Element multi,UUID actor,Book book) {
    visitCards(book,null,item->{
      var href=url(book)+DavUris.encode(item.name());
      match.member(multi,href,
          (parent,selection)->describe(parent,actor,href,selection,book,item,false));
    });
  }

  private Reply directoryReport(HttpServletRequest req,UUID actor,List<String> path,
      Book book,Entry item,Element report) {
    var directory=directory(actor);
    var depths=Collections.list(req.getHeaders("Depth"));
    if(is(report,DAV,"principal-match")){
      if(item!=null) throw new DavException(403,d("supported-report"));
      var match=directory.memberMatch(report,depths);
      var multi=add(document(),d("multistatus"));
      if (path.isEmpty()) {
        match.member(multi,directory.href(null),(parent,props)->directory.describe(parent,null,props,0));
        match.principals(multi);
        match.member(multi,booksRoot(),(parent,props)->describe(parent,actor,booksRoot(),props,null,null,false));
      }
      if(path.isEmpty()||path.equals(List.of("addressbooks"))){
        match.member(multi,home(actor),(parent,props)->describe(parent,actor,home(actor),props,null,null,false));
      }
      if (!match.self()) {
        if(book!=null) matchCards(match,multi,actor,book);
        else for(var child:visibleBooks(actor)) {
          if(!child.rights.read()) continue;
          match.member(multi,url(child),
              (parent,props)->describe(parent,actor,url(child),props,child,null,false));
          matchCards(match,multi,actor,child);
        }
      }
      return new Reply(207,multi);
    }
    if(is(report,DAV,"expand-property")){
      var expansion=new ExpandProperty(report);
      var multi=add(document(),d("multistatus"));
      walk(multi,actor,path,book,item,expansion.selection(),ExpandProperty.depth(depths));
      expansion.expand(multi,(parent,href,props)->resolveReference(parent,actor,directory,href,props));
      return new Reply(207,multi);
    }
    var result=directory.report(report,depths,false,null,book==null?Set.of(actor):book.rights.visible(),null);
    return new Reply(result.status(),result.body());
  }

  private void resolveReference(Element parent,UUID actor,PrincipalDirectory directory,String href,Element props) {
    var path=parts(href);
    if(!path.isEmpty()&&path.getFirst().equals("principals")){
      UUID id=directory.target(DavUris.rawPath(href,deployment.publicBaseUrl()));
      directory.describe(parent,id,props,0);
      return;
    }
    if(path.isEmpty()){
      describe(parent,actor,deployment.davRoot(),props,null,null,false);
      return;
    }
    if(path.equals(List.of("addressbooks"))){
      describe(parent,actor,booksRoot(),props,null,null,false);
      return;
    }
    if(path.size()<2||path.size()>4||path.size()==2&&!namespace(path).equals(actor))
      throw new DavException(404,null);
    if(path.size()==2){
      describe(parent,actor,home(actor),props,null,null,false);
      return;
    }
    var books=db.query("SELECT b.* FROM public.address_books b JOIN public.accounts o ON o.id=b.owner_id AND o.enabled WHERE b.owner_id=? AND b.name=?",
        books(actor),namespace(path),path.get(2));
    if(books.isEmpty())throw new DavException(404,null);
    var book=books.getFirst();
    book.rights.requireRead();
    Entry entry=null;
    if(path.size()==4){
      var cards=new ArrayList<Entry>(1);
      visitCards(book,path.getLast(),cards::add);
      if(cards.isEmpty())throw new DavException(404,null);
      entry=cards.getFirst();
    }
    walk(parent,actor,path,book,entry,props,0);
  }

  // RFC 4918 §14.20 and Appendix A.3. Only a missing body implicitly requests allprop.
  private static Element propfind(HttpServletRequest r,byte[] body) {
    if(body.length==0) return null;
    var request=requestXml(r,body);
    if(!is(request,DAV,"propfind"))throw new DavException(400,null);
    var parts=children(request,DAV,"prop","allprop","propname","include");
    if (!scalarText(request).isBlank() || !(parts.size()==1 && !is(parts.getFirst(),DAV,"include")
        || parts.size()==2 && child(request,DAV,"allprop")!=null && child(request,DAV,"include")!=null))
      throw new DavException(400,null);
    for (var part:parts) {
      if (!scalarText(part).isBlank()) throw new DavException(400,null);
      if ((is(part,DAV,"allprop") || is(part,DAV,"propname"))
          && !children(part,DAV,"prop","include","propname","allprop","href").isEmpty()) throw new DavException(400,null);
      if (is(part,DAV,"prop") || is(part,DAV,"include"))
        for (var property:children(part))
          if (!scalarText(property).isBlank()) throw new DavException(400,null);
    }
    return request;
  }

  private Reply properties(HttpServletRequest req,byte[] body,UUID owner,List<String> path,Book book,Entry entry){
    // RFC 4918 §10.2. Leaf resources have no traversal scope.
    String depth=entry==null?req.getHeader("Depth"):"0";
    if(entry==null && (Collections.list(req.getHeaders("Depth")).size()!=1 || !List.of("0","1").contains(depth==null?"":depth))) throw new DavException(403,d("propfind-finite-depth"));
    var request=propfind(req,body);
    var root=add(document(),d("multistatus"));
    walk(root,owner,path,book,entry,request,Integer.parseInt(depth));
    return new Reply(207,root);
  }

  private void walk(Element root,UUID owner,List<String> path,Book book,Entry entry,Element request,int depth){
    String href=path.isEmpty()?deployment.davRoot():path.size()==1?booksRoot():book!=null?url(book)+(entry==null?"":DavUris.encode(entry.name())):home(owner);
    describe(root,owner,href,request,book,entry,false);
    if(depth>0&&entry==null) {
      if(book!=null) {
        visitCards(book,null,item->
            describe(root,owner,href+DavUris.encode(item.name()),request,book,item,false));
      } else if(href.equals(home(owner))) {
        for(var child:visibleBooks(owner)){
          if(child.rights.read())
            walk(root,owner,List.of("addressbooks",child.rights.owner().toString(),child.name()),child,null,request,depth-1);
        }
      } else if(path.isEmpty()){
        directory(owner).describe(root,null,request,depth-1);
        walk(root,owner,List.of("addressbooks"),null,null,request,depth-1);
      } else if (href.equals(booksRoot())) {
        walk(root,owner,List.of("addressbooks",owner.toString()),null,null,request,depth-1);
      }
    }
  }

  private void describe(Element root,UUID owner,String href,Element request,Book book,Entry item,boolean report){
    var response=add(root,d("response"));
    text(response,d("href"),href);
    Set<QName> supported=new LinkedHashSet<>(List.of(d("resourcetype"),d("displayname"),d("current-user-principal"),d("owner")));
    var dead=PropertyUpdate.decode(item!=null?item.dead():book!=null?book.dead():null);
    supported.addAll(dead.keySet());
    supported.addAll(DavAcl.PROPERTIES);
    supported.addAll(List.of(d("principal-collection-set"),d("supported-report-set")));
    if(item!=null) {
      supported.addAll(List.of(d("getetag"),d("getcontenttype"),d("getcontentlength"),d("getlastmodified")));
      supported.add(card("supported-collation-set"));
      // RFC 6352 §10.4. address-data is a report selector, never an enumerated property.
      if(report && request!=null && child(request,DAV,"prop")!=null)supported.add(card("address-data"));
    } else if(book!=null) supported.addAll(List.of(card("supported-address-data"),card("max-resource-size"),
        card("supported-collation-set"),d("sync-token")));
    var explicit=request==null?null:child(request,DAV,"prop");
    boolean names=request!=null&&child(request,DAV,"propname")!=null;
    Set<QName> requested=new LinkedHashSet<>();
    if(explicit!=null)for(var prop:children(explicit))requested.add(name(prop));
    else if(names)requested.addAll(supported);
    else {
      for(var key:supported)
        if(!DavAcl.PROPERTIES.contains(key)&&((dead.containsKey(key)&&!NS.equals(key.getNamespaceURI()))||DAV.equals(key.getNamespaceURI())&&!List.of("owner","current-user-principal","principal-collection-set","sync-token","supported-report-set").contains(key.getLocalPart())))requested.add(key);
      var include=request==null?null:child(request,DAV,"include");
      if(include!=null)for(var prop:children(include))requested.add(name(prop));
    }
    String projection=null;
    if(report && item!=null && explicit!=null && requested.contains(card("address-data"))){
      try {
        projection=ContactQuery.render(required(explicit,NS,"address-data"),item.content(),item.version());
      } catch (DavException failure) {
        if(!card("supported-address-data-conversion").equals(failure.condition())) throw failure;
        // RFC 6352 §§5.1.1 and 8.7.2. This response is a failure, its siblings can succeed.
        text(response,d("status"),"HTTP/1.1 415 Unsupported Media Type");
        add(add(response,d("error")),failure.condition());
        return;
      }
    }
    for(boolean found:new boolean[]{true,false}){
      var keys=requested.stream().filter(k->supported.contains(k)==found).toList();
      if(keys.isEmpty()&&(!requested.isEmpty()||!found))continue;
      var stat=add(response,d("propstat"));var props=add(stat,d("prop"));
      for(var key:keys){
        if(!found||names){add(props,key);continue;}
        if(DavAcl.PROPERTIES.contains(key)){
          var principals=new PrincipalDirectory(db,owner,
              deployment.davRoot()+"principals/",Set.of(),ignored->Map.of());
          if(book==null)AddressAccess.namespaceProperties(props,key,owner,!href.equals(home(owner)),principals);
          else book.rights.properties(props,key,item!=null,url(book),principals);
          continue;
        }
        if(dead.containsKey(key)){appendCopy(props,parse(dead.get(key)));continue;}
        switch(key.getLocalPart()){
          case "resourcetype" -> {
            var type=add(props,key);
            if(item==null){add(type,d("collection"));if(book!=null)add(type,card("addressbook"));}
          }
          case "displayname" -> text(props,key,item!=null?item.name():book!=null?book.display():"Contacts");
          case "current-user-principal" -> text(add(props,key),d("href"),principal(owner));
          case "owner" -> text(add(props,key),d("href"),principal(book==null?owner:book.rights.owner()));
          case "principal-collection-set" -> text(add(props,key),d("href"),deployment.davRoot()+"principals/");
          case "sync-token" -> text(props,key,book.token());
          case "max-resource-size" -> text(props,key,"1048576");
          case "supported-report-set" -> {
            var reports=add(props,key);
            for(var reportName:PrincipalDirectory.REPORTS)
              if(item==null||!reportName.equals(d("principal-match")))
                add(add(add(reports,d("supported-report")),d("report")),reportName);
            if(book!=null)for(var reportName:List.of(card("addressbook-multiget"),card("addressbook-query"),d("sync-collection"))){
              if(item==null||!reportName.equals(d("sync-collection")))
                add(add(add(reports,d("supported-report")),d("report")),reportName);
            }
          }
          case "supported-address-data" -> {
            var types=add(props,key);
            for(String version:List.of("3.0","4.0")){
              var type=add(types,card("address-data-type"));
              type.setAttribute("content-type","text/vcard");type.setAttribute("version",version);
            }
          }
          case "supported-collation-set" -> {
            var values=add(props,key);
            for(String value:List.of("i;ascii-casemap","i;unicode-casemap"))
              text(values,card("supported-collation"),value);
          }
          case "getetag" -> text(props,key,item.etag());
          case "getlastmodified" -> text(props,key,HttpDateValues.format(item.modified()));
          case "getcontenttype" -> text(props,key,"text/vcard;charset=UTF-8;version="+item.version());
          case "getcontentlength" -> text(props,key,Long.toString(item.content().length));
          case "address-data" -> {
            var selection=required(explicit,NS,"address-data");
            var data=text(props,key,projection);
            data.setAttribute("content-type","text/vcard");
            data.setAttribute("version",ContactQuery.version(selection));
          }
          default -> throw new IllegalStateException();
        }
      }
      text(stat,d("status"),found?"HTTP/1.1 200 OK":"HTTP/1.1 404 Not Found");
    }
  }

  // RFC 4918 §8.3. Use absolute URIs for errors as well as successes.
  // Never fetch a URI submitted as a multiget target.
  private String absoluteHref(String href){
    return deployment.publicBaseUrl().resolve(href).toASCIIString();
  }

  private static void missing(Element root,String url){
    var response=add(root,d("response"));text(response,d("href"),url);
    text(response,d("status"),"HTTP/1.1 404 Not Found");
  }

  private Reply report(UUID owner,Book book,Entry member,Element request,String depth){
    var root=add(document(),d("multistatus"));
    var base=url(book);
    if(is(request,NS,"addressbook-multiget")){
      var links=children(request,DAV,"href");
      if(links.isEmpty())throw new DavException(400,null);
      var emitted=new HashSet<String>();
      for(var link:links){
        String href=scalarText(link);
        final List<String> target;
        try {
          target=parts(href);
        } catch (DavException invalidHref) {
          if (invalidHref.status()!=403) throw invalidHref;
          String failed=absoluteHref(href);
          if (emitted.add(failed)) missing(root,failed);
          continue;
        }
        if(href.endsWith("/") || target.size()!=4||!target.subList(0,3).equals(parts(base))||
            member!=null&&!member.name().equals(target.getLast())) {
          String failed=absoluteHref(href);
          if (emitted.add(failed)) missing(root,failed);
          continue;
        }
        String canonical=base+DavUris.encode(target.getLast());
        if (!emitted.add(canonical)) continue;
        var item=find(book.id(),target.getLast());
        if(item==null)missing(root,canonical);
        else describe(root,owner,canonical,request,book,item,true);
      }
    } else if(is(request,NS,"addressbook-query")) {
      var filter=required(request,NS,"filter");
      ContactQuery.validate(filter);
      var limit=child(request,NS,"limit");
      int maximum=limit==null?1000:ContactQuery.limit(required(limit,NS,"nresults"));
      if (member == null && "0".equals(depth)) return new Reply(207,root);
      var count=new int[]{0};
      String scope = member == null ? "" : " AND id=?";
      db.query("SELECT * FROM public.address_objects WHERE book_id=?"+scope+" ORDER BY name",ps->{
        ps.setObject(1,book.id());
        if (member != null) ps.setObject(2,member.id());
        ps.setFetchSize(8);
      },(org.springframework.jdbc.core.RowCallbackHandler)rs->{
        var item=entry(rs,0);
        if(count[0]>maximum)return;
        if(!ContactQuery.matches(filter,Contact.parse(item.content())))return;
        if(++count[0]<=maximum)describe(root,owner,base+DavUris.encode(item.name()),request,book,item,true);
      });
      if(count[0]>maximum){
        var truncated=add(root,d("response"));
        // RFC 6352 §8.6.2 identifies the query target, even when a zero limit
        // truncates the single result of a report on an address object.
        text(truncated,d("href"),member==null?base:base+DavUris.encode(member.name()));
        text(truncated,d("status"),"HTTP/1.1 507 Insufficient Storage");
        add(add(truncated,d("error")),d("number-of-matches-within-limits"));
      }
    } else if(is(request,DAV,"sync-collection") && member==null){
      SyncWindow.validate(request);
      if(!scalarText(required(request,DAV,"sync-level")).equals("1"))throw new DavException(403,d("sync-traversal-supported"));
      String token=scalarText(required(request,DAV,"sync-token"));
      sync(root,request,owner,book,token);
    } else throw new DavException(403,d("supported-report"));
    return new Reply(207,root);
  }
  private static final String PAGE="urn:busystack:contacts-page:";

  private SyncWindow window(Book book,String token){
    if(token.isEmpty())return new SyncWindow(0,book.revision(),true,"");
    try {
      if(token.startsWith(PAGE)){
        var id=UUID.fromString(token.substring(PAGE.length()));
        if(!token.equals(PAGE+id))throw new IllegalArgumentException();
        var pages=db.query("""
            SELECT * FROM public.contact_pages WHERE id=? AND book_id=? AND expires_at>now()
            """,(rs,n)->new SyncWindow(rs.getLong("from_revision"),rs.getLong("through_revision"),
                rs.getBoolean("initial"),rs.getString("last_name")),id,book.id());
        if(pages.size()!=1||pages.getFirst().through()>book.revision())throw new IllegalArgumentException();
        return pages.getFirst();
      }
      String prefix=book.prefix();
      if(!token.startsWith(prefix))throw new IllegalArgumentException();
      long revision=Long.parseLong(token.substring(prefix.length()));
      if(revision<book.lower()||!token.equals(prefix+revision))throw new IllegalArgumentException();
      return new SyncWindow(revision,book.revision(),false,"");
    } catch(IllegalArgumentException invalid){throw new DavException(403,d("valid-sync-token"));}
  }

  private void sync(Element root,Element request,UUID owner,Book book,String token) {
    var window=window(book,token);
    int limit=SyncWindow.limit(request,500);
    var base=url(book);
    // Selection happens entirely within the original high watermark. Current objects
    // may have been changed or deleted since the preceding REPORT.
    var names=db.queryForList("""
        SELECT name FROM (
          SELECT DISTINCT ON (name) name,etag FROM public.contact_changes
          WHERE book_id=? AND revision>? AND revision<=? AND name>?
          ORDER BY name,revision DESC
        ) AS latest WHERE (NOT ? OR etag IS NOT NULL) ORDER BY name LIMIT ?
        """,String.class,book.id(),window.after(),window.through(),window.lastKey(),window.initial(),limit+1);
    for(var name:names.subList(0,Math.min(names.size(),limit))){
      var item=db.queryForObject("""
          SELECT book_id AS id,name,content,etag,version,modified_at,dead FROM public.contact_changes
          WHERE book_id=? AND revision<=? AND name=? ORDER BY revision DESC LIMIT 1
          """,(rs,n)->rs.getString("etag")==null?null:entry(rs,n),book.id(),window.through(),name);
      if(item==null)missing(root,base+DavUris.encode(name));
      else describe(root,owner,base+DavUris.encode(name),request,book,item,false);
    }
    String next=book.prefix()+window.through();
    db.update("DELETE FROM public.contact_pages WHERE book_id=? AND expires_at<=now()",book.id());
    if(names.size()>limit) {
      var cursor=window.next(names.get(limit-1));
      UUID id=db.queryForObject("""
          INSERT INTO public.contact_pages(book_id,from_revision,through_revision,initial,last_name)
          VALUES (?,?,?,?,?)
          ON CONFLICT (book_id,from_revision,through_revision,initial,last_name)
          DO UPDATE SET expires_at=EXCLUDED.expires_at RETURNING id
          """,UUID.class,book.id(),cursor.after(),cursor.through(),cursor.initial(),cursor.lastKey());
      next=PAGE+id;
    }
    SyncWindow.finish(root,base,next,names.size()>limit);
  }
}
