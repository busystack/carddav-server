ALTER TABLE public.address_books ADD COLUMN access_epoch uuid;
ALTER TABLE public.address_books ADD COLUMN access_revision bigint NOT NULL DEFAULT 0;
CREATE TABLE public.address_grants (
  book_id uuid NOT NULL REFERENCES public.address_books(id) ON DELETE CASCADE,
  principal_id uuid NOT NULL REFERENCES public.dav_principals(id),
  writable boolean NOT NULL,
  position integer NOT NULL CHECK(position BETWEEN 0 AND 999),
  PRIMARY KEY(book_id,principal_id),
  UNIQUE(book_id,position)
);
CREATE INDEX address_grants_principal ON public.address_grants(principal_id,book_id);
CREATE VIEW public.address_effective_access AS
  SELECT g.book_id,m.account_id,bool_or(g.writable) AS writable
  FROM public.address_grants g JOIN (
    SELECT id AS principal_id,id AS account_id FROM public.accounts WHERE enabled
    UNION ALL
    SELECT m.group_id,m.account_id FROM public.sharing_group_members m
      JOIN public.accounts a ON a.id=m.account_id AND a.enabled
  ) m USING (principal_id)
  GROUP BY g.book_id,m.account_id;

-- The same book row serializes a membership transition and contact publications.
CREATE FUNCTION public.address_group_change() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE book uuid;
BEGIN
  FOR book IN SELECT b.id FROM public.address_books b
      WHERE EXISTS (SELECT FROM public.address_grants g WHERE g.book_id=b.id
        AND g.principal_id IN (OLD.group_id,NEW.group_id))
      ORDER BY b.id FOR UPDATE LOOP
    UPDATE public.address_books SET access_epoch=gen_random_uuid(), access_revision=revision WHERE id=book;
    DELETE FROM public.contact_pages WHERE book_id=book;
  END LOOP;
  RETURN NULL;
END $$;
CREATE TRIGGER address_member_change AFTER INSERT OR UPDATE OR DELETE ON public.sharing_group_members
  FOR EACH ROW EXECUTE FUNCTION public.address_group_change();
