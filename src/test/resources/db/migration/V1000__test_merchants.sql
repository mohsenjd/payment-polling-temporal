-- Test-only merchants (this file is on the test classpath only). Key: test-key-<id>.
insert into merchants (id, name)
select id, 'Test ' || id
from (values ('m_it'), ('m_other'), ('m_bulk'), ('m_dl'), ('m_rec'), ('m_sec'), ('m_list'), ('m_ref'),
             ('m_keys'), ('m_keys2'), ('m_rl'), ('m_audit'), ('m_audit_a'), ('m_audit_b'), ('m_settle'), ('m_charge'), ('m_stmt_a'), ('m_stmt_b'), ('m_hook'), ('m_hook_other'), ('m_deliv'), ('m_deliv_other'), ('m_rot'), ('m_rot_other'), ('m_health'), ('m_health_other'), ('m_expiry'), ('m_expiry_idle'), ('m_ownkeys'), ('m_ownkeys_other')) as t(id);

insert into merchant_api_keys (id, merchant_id, name, key_hash, key_prefix, created_by)
select gen_random_uuid(), id, 'Test key', encode(sha256(convert_to('test-key-' || id, 'UTF8')), 'hex'),
       left('test-key-' || id, 16), 'test seed'
from merchants where id like 'm\_%' and id not in ('m_123', 'm_demo', 'm_northwind');
