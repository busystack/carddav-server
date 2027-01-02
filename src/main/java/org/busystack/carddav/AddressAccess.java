package org.busystack.carddav;

import static org.busystack.dav.protocol.DavXml.*;

import java.util.*;
import javax.xml.namespace.QName;
import org.busystack.dav.config.DeploymentProperties;
import org.busystack.dav.identity.PrincipalDirectory;
import org.busystack.dav.protocol.*;
import org.busystack.dav.protocol.DavAcl.Privilege;
import org.springframework.jdbc.core.JdbcTemplate;
import org.w3c.dom.Element;

/** Book grants are inherited by cards. Only the owner can change the ACL or remove the book. */
final class AddressAccess {
  private final JdbcTemplate db;
  private final DeploymentProperties deployment;
  AddressAccess(JdbcTemplate db,DeploymentProperties deployment){this.db=db;this.deployment=deployment;}

  enum Resource { ROOT, HOME, BOOK, CARD }

  private static Privilege supported(Resource resource) {
    var read=new Privilege("read","Read contacts and visible permissions",false,
        new Privilege("read-current-user-privilege-set","Read your permissions",true),
        new Privilege("read-acl","Read the visible ACL entries",true));
    if(resource==Resource.ROOT)return new Privilege("all","All discovery privileges",false,read);
    // RFC 3744 §3.12 requires the same four aggregated privileges even when
    // the resource type itself rules out a particular operation. In particular,
    // bind on a card does not turn it into a collection, nor does unbind on
    // a book permit deleting that book from the owner's home collection.
    var write=new Privilege("write","Modify allowed content, properties and membership",false,
        new Privilege("write-properties","Update writable properties",true),
        new Privilege("write-content","Replace writable content",true),
        new Privilege("bind","Add collection members",true),
        new Privilege("unbind","Remove collection members",true));
    if(resource!=Resource.BOOK)return new Privilege("all","All resource privileges",false,read,write);
    return new Privilege("all","All address book privileges",false,read,write,
        new Privilege("write-acl","Manage sharing",true));
  }

  static void namespaceProperties(Element props,QName key,UUID actor,boolean root,
      PrincipalDirectory directory) {
    var effective=root?List.of(d("read"),d("all")):List.of(d("read"),d("write"),d("all"));
    var ace=new DavAcl.Ace(directory.href(actor),Set.of(d("all")),true,null);
    DavAcl.render(props,key,supported(root?Resource.ROOT:Resource.HOME),effective,List.of(ace));
  }

  record Grant(UUID id,boolean write,boolean applies){}
  record Rights(UUID owner,boolean administrator,boolean read,boolean write,List<Grant> grants) {
    Set<UUID> visible(){
      var ids=new LinkedHashSet<UUID>();
      ids.add(owner);
      for(var grant:grants)ids.add(grant.id);
      return ids;
    }
    void requireRead(){if(!read)throw new DavException(404,null);}
    void requireWrite(String href){requireRead();if(!write)throw DavAcl.denied(href,"write");}
    void properties(Element props,QName key,boolean card,String book,PrincipalDirectory directory) {
      // RFC 3744 §§5.3–5.5: contained abstract leaves describe enforcement
      // but cannot appear in effective privilege lists or ACE grants.
      var privileges=new LinkedHashSet<>(List.of(d("read")));
      if(write)privileges.add(d("write"));
      if(administrator)privileges.add(d("all"));
      var entries=new ArrayList<DavAcl.Ace>();
      entries.add(new DavAcl.Ace(directory.href(owner),Set.of(d("all")),true,null));
      for(var grant:grants)entries.add(new DavAcl.Ace(directory.href(grant.id),
          grant.write?Set.of(d("read"),d("write")):Set.of(d("read")),false,card?book:null));
      DavAcl.render(props,key,supported(card?Resource.CARD:Resource.BOOK),privileges,entries);
    }
  }

  Rights rights(UUID actor,UUID book,UUID owner) {
    var grants=db.query("""
        SELECT g.principal_id,g.writable,(g.principal_id=? OR m.account_id IS NOT NULL) AS applies
        FROM public.address_grants g LEFT JOIN public.sharing_group_members m
            ON m.group_id=g.principal_id AND m.account_id=?
        WHERE g.book_id=? ORDER BY g.position
        """,(rs,n)->new Grant(rs.getObject(1,UUID.class),rs.getBoolean(2),rs.getBoolean(3)),actor,actor,book);
    boolean admin=actor.equals(owner);
    if(!admin) grants=grants.stream().filter(Grant::applies).toList();
    return new Rights(owner,admin,admin||!grants.isEmpty(),
        admin||grants.stream().anyMatch(Grant::write),grants);
  }

  Set<UUID> visible(UUID actor) {
    var ids=db.queryForList("""
        SELECT b.owner_id FROM public.address_books b JOIN public.address_effective_access a
          ON a.book_id=b.id JOIN public.accounts o ON o.id=b.owner_id AND o.enabled WHERE a.account_id=?
        UNION SELECT g.principal_id FROM public.address_grants g
          JOIN public.address_books b ON b.id=g.book_id WHERE b.owner_id=? LIMIT 10001
        """,UUID.class,actor,actor);
    if(ids.size()>10000)throw new DavException(507,d("number-of-matches-within-limits"));
    return Set.copyOf(ids);
  }

  void replace(UUID owner,UUID book,Element acl,PrincipalDirectory directory) {
    var entries=DavAcl.parseGrants(acl,owner,supported(Resource.BOOK),
        href->directory.grantTarget(href,deployment.publicBaseUrl()));
    for(var value:entries.values())
      if(!value.contains(d("read"))||!Set.of(d("read"),d("write")).containsAll(value))
        throw new DavException(403,d("no-ace-conflict"));
    var expected=entries.entrySet().stream().map(e->new Grant(e.getKey(),e.getValue().contains(d("write")),false)).toList();
    var stored=rights(owner,book,owner).grants.stream().map(g->new Grant(g.id,g.write,false)).toList();
    if(expected.equals(stored))return;
    db.update("DELETE FROM public.address_grants WHERE book_id=?",book);
    int position=0;
    for(var grant:expected)db.update("""
        INSERT INTO public.address_grants(book_id,principal_id,writable,position) VALUES (?,?,?,?)
        """,book,grant.id,grant.write,position++);
    db.update("UPDATE public.address_books SET access_epoch=gen_random_uuid(),access_revision=revision WHERE id=?",book);
    db.update("DELETE FROM public.contact_pages WHERE book_id=?",book);
  }
}
