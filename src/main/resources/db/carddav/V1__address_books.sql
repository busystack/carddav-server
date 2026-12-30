CREATE TABLE public.address_books (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  owner_id uuid NOT NULL REFERENCES public.accounts(id),
  name text COLLATE "C" NOT NULL CHECK (octet_length(name) BETWEEN 1 AND 255),
  display_name text NOT NULL,
  revision bigint NOT NULL DEFAULT 0,
  UNIQUE(owner_id,name)
);
CREATE TABLE public.address_objects (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  book_id uuid NOT NULL REFERENCES public.address_books(id) ON DELETE CASCADE,
  name text COLLATE "C" NOT NULL CHECK (octet_length(name) BETWEEN 1 AND 255),
  uid text COLLATE "C" NOT NULL CHECK (octet_length(uid) BETWEEN 1 AND 1024),
  content bytea NOT NULL CHECK (octet_length(content) BETWEEN 1 AND 1048576),
  version text NOT NULL CHECK (version IN ('3.0','4.0')),
  etag text NOT NULL,
  modified_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  UNIQUE(book_id,name), UNIQUE(book_id,uid)
);
CREATE TABLE public.contact_values (
  card_id uuid NOT NULL REFERENCES public.address_objects(id) ON DELETE CASCADE,
  ordinal integer NOT NULL,
  property text NOT NULL,
  value text NOT NULL,
  PRIMARY KEY(card_id,ordinal)
);
CREATE INDEX contact_values_property ON public.contact_values(property,card_id);
CREATE TABLE public.contact_changes (
  book_id uuid NOT NULL REFERENCES public.address_books(id) ON DELETE CASCADE,
  revision bigint NOT NULL,
  name text NOT NULL,
  content bytea,
  etag text,
  version text,
  PRIMARY KEY (book_id,revision),
  CHECK ((content IS NULL)=(etag IS NULL))
);
CREATE INDEX contact_changes_latest ON public.contact_changes(book_id,name,revision DESC);
