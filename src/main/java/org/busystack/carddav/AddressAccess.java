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

  private static Privilege supported(boolean card) {
    var read=new Privilege("read","Read contacts and visible permissions",false,
        new Privilege("read-current-user-privilege-set","Read your permissions",true),
        new Privilege("read-acl","Read the visible ACL entries",true));
    var props=new Privilege("write-properties","Update writable properties",true);
    if(card)return new Privilege("all","All contact privileges",true,read,
        new Privilege("write","Edit the contact",false,props,
            new Privilege("write-content","Replace the contact",true)));
    return new Privilege("all","All address book privileges",true,read,
        new Privilege("write","Edit contacts and book properties",false,props,
            new Privilege("bind","Add contacts",true),new Privilege("unbind","Remove contacts",true)),
        new Privilege("write-acl","Manage sharing",true));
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
      var privileges=new LinkedHashSet<>(List.of(d("read"),d("read-acl"),d("read-current-user-privilege-set")));
      if(write) {
        privileges.add(d("write"));
        privileges.add(d("write-properties"));
        if(card)privileges.add(d("write-content"));
        else privileges.addAll(List.of(d("bind"),d("unbind")));
      }
      if(administrator){
        privileges.add(d("all"));
        if(!card)privileges.add(d("write-acl"));
      }
      var entries=new ArrayList<DavAcl.Ace>();
      entries.add(new DavAcl.Ace(directory.href(owner),Set.of(d("all")),true,null));
      for(var grant:grants)entries.add(new DavAcl.Ace(directory.href(grant.id),
          grant.write?Set.of(d("read"),d("write")):Set.of(d("read")),false,card?book:null));
      DavAcl.render(props,key,supported(card),privileges,entries);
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
          ON a.book_id=b.id WHERE a.account_id=?
        UNION SELECT g.principal_id FROM public.address_grants g
          JOIN public.address_books b ON b.id=g.book_id WHERE b.owner_id=? LIMIT 10001
        """,UUID.class,actor,actor);
    if(ids.size()>10000)throw new DavException(507,d("number-of-matches-within-limits"));
    return Set.copyOf(ids);
  }

  void replace(UUID owner,UUID book,Element acl,PrincipalDirectory directory) {
    var entries=DavAcl.parseGrants(acl,owner,supported(false),
        href->directory.grantTarget(href,deployment.publicBaseUrl()));
    for(var value:entries.values())
      if(!value.contains(d("read"))||!Set.of(d("read"),d("write")).containsAll(value))
        throw new DavException(403,d("not-supported-privilege"));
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
