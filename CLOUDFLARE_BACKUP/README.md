# Cloudflare Partypark backend backup
Backup date: 2026-11-30

## Worker
- Name: partypark-backend
- Source snapshot: copied from ashraf673/Watchnow2 test branch at backend/worker/src/index.js
- Cloudflare deployment observed: 2026-11-28
- Compatibility date: 2026-11-12
- Handlers: fetch, scheduled
- Cron: 17 2 * * *

## D1
- Database: partypark-db
- Database ID: e67cd149-336b-4f50-90dd-f1265bfa1d3f
- Observed table count from Cloudflare API: 0
- Cloudflare SQL export job completed, but its signed download endpoint was inaccessible from this session. No SQL dump is included.

## Bindings / secrets
- DB (D1)
- FIREBASE_WEB_API_KEY (secret_text)
- GOOGLE_CLIENT_ID (secret_text)
- GOOGLE_CLIENT_SECRET (secret_text)
- GOOGLE_REFRESH_TOKEN (secret_text)

Cloudflare does not reveal existing secret values through its API. Re-enter those values manually if restoring the Worker.
