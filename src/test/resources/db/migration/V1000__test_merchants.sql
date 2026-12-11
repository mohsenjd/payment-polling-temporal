-- Test-only merchants (this file is on the test classpath only). Key: test-key-<id>.
insert into merchants (id, name, api_key_hash)
select id, 'Test ' || id, encode(sha256(convert_to('test-key-' || id, 'UTF8')), 'hex')
from (values ('m_it'), ('m_other'), ('m_bulk'), ('m_dl'), ('m_rec'), ('m_sec'), ('m_list'), ('m_ref')) as t(id);
