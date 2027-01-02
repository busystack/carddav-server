-- Revoking an account invalidates both completed synchronization tokens
-- and cursors, including grants via groups. Do not wait until reactivation:
-- a prior snapshot must not become usable again after a visibility change.
CREATE FUNCTION public.address_account_change() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE book uuid;
BEGIN
  FOR book IN SELECT b.id FROM public.address_books b
      WHERE b.owner_id=NEW.id OR EXISTS (
        SELECT FROM public.address_grants g WHERE g.book_id=b.id AND
          (g.principal_id=NEW.id OR EXISTS (
            SELECT FROM public.sharing_group_members m
            WHERE m.group_id=g.principal_id AND m.account_id=NEW.id)))
      ORDER BY b.id FOR UPDATE LOOP
    UPDATE public.address_books SET access_epoch=gen_random_uuid(), access_revision=revision WHERE id=book;
    DELETE FROM public.contact_pages WHERE book_id=book;
  END LOOP;
  RETURN NULL;
END $$;
CREATE TRIGGER address_account_state AFTER UPDATE OF enabled ON public.accounts
  FOR EACH ROW WHEN (OLD.enabled IS DISTINCT FROM NEW.enabled)
  EXECUTE FUNCTION public.address_account_change();

-- A restored backup can subsequently allocate revisions already observed by
-- clients on the original timeline. Fence the entire restored namespace.
CREATE FUNCTION public.address_recovery_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  UPDATE public.address_books SET access_epoch=gen_random_uuid(), access_revision=revision;
  DELETE FROM public.contact_pages;
  RETURN NULL;
END $$;
CREATE TRIGGER address_recovery_state AFTER UPDATE OF recovery_epoch ON public.system_state
  FOR EACH ROW WHEN (OLD.recovery_epoch IS DISTINCT FROM NEW.recovery_epoch)
  EXECUTE FUNCTION public.address_recovery_change();
