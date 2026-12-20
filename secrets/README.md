# Тайни (не се комитват)

| Файл | Съдържание | Как се създава |
|---|---|---|
| `tms_master_key` | 32 байта в base64 – главен ключ за AES-256-GCM | `openssl rand -base64 32 > secrets/tms_master_key` |
| `db_password` | парола на PostgreSQL потребителя `tms` | `openssl rand -base64 24 > secrets/db_password` |

Загубата на `tms_master_key` означава загуба на всички процесорни тайни в базата. Пази копие извън сървъра (сейф / password manager).
