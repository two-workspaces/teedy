# Deploy and Host Teedy on Railway

[![Deploy on Railway](https://railway.com/button.svg)](https://railway.com/deploy/teedy-document-management?referralCode=sLjDXb&utm_medium=integration&utm_source=button&utm_campaign=teedy)

[Teedy](https://github.com/sismics/docs) is an open-source document manager for people and small teams. You upload PDFs, scans, photos and Office files, it reads the text in them, scans included, and you find them again by any word. Tags, sharing links, users, groups and approval workflows are built in. This template runs the official image, pinned to release 1.12, with Postgres.

## About Hosting Teedy

- **No default login.** Teedy starts with the public password `admin`/`admin`. Here the password of `admin` is generated and set before the first request is answered, and Teedy doesn't open without it.
- **Security fixes on top of 1.12.** In 1.12 anyone who knows a document's address can open it without signing in ([CVE-2026-142322](https://nvd.nist.gov/vuln/detail/CVE-2026-142322)); this image closes that. It also refuses changes sent from other websites ([CVE-2024-54851](https://nvd.nist.gov/vuln/detail/CVE-2024-54851)) and makes an address wait after ten failed sign-ins.
- **Text recognition that fits a small server.** Files are read in turn, with far less memory per page than the stock image needs, and a restart in the middle loses none of them.
- **Two services, two volumes.** Teedy keeps the files, encrypted, and the search index on its volume. Postgres is reachable only inside the project.
- **A clear page instead of a crash loop.** If a variable is wrong, or Postgres doesn't answer, the domain says what to fix.

## Common Use Cases

- A searchable archive of invoices, contracts and letters, scans included
- Shared documents for a small team, with groups, permissions and approval steps
- Sending someone a link to one document instead of an email attachment
- Collecting attachments from a mailbox into one place

## Dependencies for Teedy Hosting

- Postgres (included)

### Deployment Dependencies

- [Teedy on GitHub](https://github.com/sismics/docs)
- [Template source on GitHub](https://github.com/two-workspaces/teedy)

### Implementation Details

**Sign in.** When the deploy is done, open the Teedy service's domain and sign in as `admin` with `TEEDY_ADMIN_PASSWORD` from the service's **Variables** tab. A password you change in Teedy stays changed; giving the variable a new value resets it, which also helps if you are locked out. There is no public sign-up, and guest access is off: add people under **Settings → Users**.

**Scans.** Each document has a language, and scans are read in that language. Set the usual one under **Settings → Configuration**; 29 languages are included. A new upload can be searched once it has been read, which took 2 to 3 seconds per scanned page on Railway. Files are read in turn, and those still waiting at a restart are picked up again.

**Email.** For password resets and workflow messages, set `DOCS_SMTP_HOSTNAME`, `DOCS_SMTP_PORT`, `DOCS_SMTP_USERNAME` and `DOCS_SMTP_PASSWORD`, and the sender address under **Settings → Configuration**. [Railway allows outbound SMTP on the Pro plan and up](https://docs.railway.com/networking/outbound-networking).

**Custom domain.** Add it to the Teedy service, then set `DOCS_BASE_URL` to `https://` and that domain.

**Storage.** Each user has a quota, set by the administrator. `DOCS_GLOBAL_QUOTA` (bytes) limits everyone together: set it a little below the size of the volume, so uploads stop before the disk is full.

**Memory.** Measured on Railway: at rest Teedy uses about 0.3 to 0.45 GB and Postgres less than 0.1 GB. Teedy runs with a 0.5 GB limit: three five-page scans and three photos of up to 48 megapixels, uploaded together while someone was browsing, were all read and found within 94 seconds. With 1 GB or more it has room to spare for large files; without a limit it stayed at 0.73 GB after the same work. Java takes its share from the service's limit; `TEEDY_HEAP_MB` changes that, and `TEEDY_OCR_FILES` sets how many files are read at once.

**Backups.** Turn on [volume backups](https://docs.railway.com/volumes/backups) for both volumes and restore them together: the keys that decrypt the files are in Postgres.

## Why Deploy Teedy on Railway?

Railway gives Teedy an HTTPS address, keeps Postgres on a private network, and redeploys without losing your documents. There is no per-user price: you pay for the memory and storage the two services use.

This is an independent community template, not affiliated with Teedy or Sismics. The wrapper is MIT licensed; Teedy is licensed under the GPL 2.0, and its source, with the few changed lines, is in the links above.
