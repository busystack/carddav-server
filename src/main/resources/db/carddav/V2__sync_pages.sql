-- The book lock orders all changes. Historical content and validators are immutable.
ALTER TABLE public.contact_changes ADD COLUMN modified_at timestamptz;
UPDATE public.contact_changes c SET modified_at = a.modified_at
  FROM public.address_objects a
  WHERE a.book_id=c.book_id AND a.name=c.name AND a.etag=c.etag;
CREATE TABLE public.contact_pages (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  book_id uuid NOT NULL REFERENCES public.address_books(id) ON DELETE CASCADE,
  from_revision bigint NOT NULL CHECK (from_revision >= 0),
  through_revision bigint NOT NULL CHECK (through_revision >= from_revision),
  initial boolean NOT NULL CHECK (NOT initial OR from_revision=0),
  last_name text COLLATE "C" NOT NULL CHECK (last_name <> ''),
  expires_at timestamptz NOT NULL DEFAULT now()+interval '24 hours',
  UNIQUE (book_id, from_revision, through_revision, initial, last_name)
);
CREATE INDEX contact_pages_expiration ON public.contact_pages(expires_at);
