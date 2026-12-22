alter table member_account
    add column withdrawal_release_pending boolean not null default false,
    add constraint ck_member_catalog_release_pending
        check (not withdrawal_release_pending or status = 'WITHDRAWING');
