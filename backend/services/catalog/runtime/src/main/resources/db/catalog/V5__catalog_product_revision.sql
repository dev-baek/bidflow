create table catalog_product_revision (
    revision_id uuid primary key,
    product_id uuid not null references catalog_product(product_id),
    description varchar(5000) not null
);

create table catalog_product_revision_image (
    revision_id uuid not null references catalog_product_revision(revision_id),
    image_id uuid not null,
    object_key varchar(1024) not null,
    thumbnail_object_key varchar(1024),
    display_order integer not null check (display_order between 0 and 9),
    primary key (revision_id, image_id),
    unique (revision_id, display_order),
    unique (revision_id, object_key)
);
