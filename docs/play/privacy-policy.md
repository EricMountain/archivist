# Privacy Policy — Archivist (Android app)

**Effective date:** [DATE]
**Last updated:** [DATE]

## In short

Archivist is a self-hosted photo backup app. It connects to a server **you** run in
**your own** AWS account. Your photos go to your storage, under your control.

The author of Archivist receives no data from you. There is no Archivist service, no
account with us, and no server of ours involved at any point. We could not see your
photos even if we wanted to, because we have no idea where they are.

This policy describes the app. If you use someone else's Archivist server, that
person's own policy governs what they do with what you upload — ask them for it.

## Who is responsible for your data

**You are**, or whoever operates the server you connect to.

Archivist is software. When you deploy it, you become the data controller for
everything it stores: it runs in your AWS account, under your domain, with credentials
only you hold. The author is a software supplier, not a processor and not a controller,
because there is nothing for them to process — no telemetry, no phone-home, no shared
backend.

The author is [NAME], contactable at [EMAIL] about the software itself (see Contact
below).

## What the app sends, and where

Archivist transmits, **only to the server address you enter**:

- Your photos and videos, encrypted on your device before they leave it
- Reduced-size previews, including a short silent preview clip of each video, encrypted the same way
- Information about your photos: dates, image dimensions, file size and type, camera
  make and model, folder and file names, search labels, and albums or favourites you
  create
- The full technical metadata block from your camera (EXIF), **encrypted** — this is
  where the exact GPS coordinates live, if your camera recorded them
- Notes you write on a photo, **encrypted** on your device. To search them, the app
  downloads your notes, still encrypted, and decrypts them only in the app's memory;
  the search text you type never leaves your device
- The approximate place each photo was taken — country, region and town — worked out on
  your device from the photo's own GPS data. If your server offers detailed map data for
  the area, also the village or neighbourhood, hamlet, park or natural feature nearby,
  which can place a photo to within a few hundred metres. No location is ever sent to a
  mapping or geocoding service. To work these out, the app may download map data for the
  area from your server, a square of map at a time, which tells your server roughly
  which area it needed
- Your account details on that server: email address, display name, sign-in identifiers

That destination is a server you chose. The app has no default server and no fallback.

## What the app sends to the author

Nothing.

No analytics, no crash reports, no diagnostics, no usage statistics, no device
identifiers, no advertising identifiers, no "anonymous" telemetry. The app contains no
third-party SDK that transmits anything anywhere.

The only network requests Archivist makes are to the server address you configured.

## Opening a location in a maps app

When a photo has a location, its detail screen shows it, and tapping it opens a maps app
installed on your device — whichever one you choose — at that photo's exact coordinates.
From that point the coordinates are in that other app, and what it does with them (for
example, loading map tiles from its own servers) is governed by its own privacy policy,
not this one. Archivist does not send them anywhere itself: this happens only when you
tap, and if no maps app is installed the app copies the coordinates instead of opening a
website.

## Sharing photos with another app

You can select photos and share them through Android's share menu, for example to a
messaging or email app. Archivist then hands that app the original files, decrypted on
your device; it never sends them anywhere itself. By default the location (GPS
coordinates) is removed from the copies shared, and you can choose to keep it. Once
shared, the files are in the app you picked, and what it does with them is governed by
its own privacy policy, not this one. The decrypted copies stay in Archivist's private
storage on your phone for up to a day, so that an app which reads them later (an email
draft, say) still can, and are deleted when you sign out.

## Preview without an account

The first screen offers "Preview without an account" as an alternative to connecting to
a server. It shows every screen in the app, including Settings, using the photos already
on your device — no account, no server, no upload. In this mode the app makes **no
network requests at all**: there is nowhere configured to send anything to. Full
functionality — actually backing up a library — requires connecting to a server you or
someone else has provisioned.

## Encryption, and what your server can see

Photos and videos are encrypted on your device using a key generated on your device.
The key is held by your enrolled devices and your recovery code, and is never
transmitted to any server. Your server stores ciphertext it cannot decrypt.

Some information is stored in **readable** form, because searching and browsing require
it. Even on your own server, it is worth knowing which:

**Readable:** dates and time zone offsets, image dimensions and file sizes, camera make
and model and lens, folder and file names, search labels, album names and favourites,
the approximate place (country, region, town) a photo was taken, and a keyed fingerprint
of each file used to avoid duplicates.

**Encrypted:** the photos and videos themselves, their previews, the raw camera
metadata block including the exact GPS coordinates, and the notes you write on photos.
Your server can see which photos have a note, roughly how long each note is (it is
padded to the next 32 bytes), and when it was changed, but not what it says.

In practice, that means a folder named "Hospital appointments" is readable, a photo
labelled "wedding" is readable, and so is the fact that it was taken in Kyoto, while the
photograph itself, the exact spot it was taken, and a note such as "Mum's last
birthday" are not.

## We cannot recover your data

There is no password reset for encrypted content, no support process that can decrypt a
library, and no back door — not for the author, not for the server operator, not for
AWS.

Keep your recovery code somewhere safe, and keep an independent copy of photos you
cannot afford to lose.

## Permissions the app asks for

**Photos and videos (`READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`)** — to read the photos in
the folders you choose to back up, and to show your device's photos in "Preview without
an account" (see above). Archivist only uploads from folders you have selected, and the
preview mode never uploads anything at all. Denying this prevents backup, and the
preview screen, from working.

**Photo & video location (`ACCESS_MEDIA_LOCATION`)** — a separate, optional permission
that only governs whether Archivist can read the location a camera already recorded
inside a photo or video's own metadata. **You can deny this.** Doing so does not stop
backup: Android hands Archivist copies of your photos and videos with that location
already removed, and there is nothing further for the app to do. This only affects what
Archivist itself can read — it is an ordinary per-app permission, like any other, so
another app you've separately granted it to would still see the original. If you allow
it for Archivist, the exact location is uploaded encrypted, and the approximate place is
uploaded readable, along with everything else — unless your library owner has
separately turned on "Strip location from uploads" in Settings, which removes both from
every device's uploads regardless of this permission. That setting applies to future
uploads only: places already stored for earlier photos stay.

**Notifications** — to show upload progress and let you stop a running backup.

Archivist never requests permission to read your device's live location
(`ACCESS_FINE_LOCATION`/`ACCESS_COARSE_LOCATION`) and never reads GPS in real time. The
only location data involved is what your camera already wrote into a photo or video —
governed by the separate permission above. The exact location is uploaded encrypted, and
the approximate place is uploaded readable.

## Data stored on your device

Archivist keeps a local cache of your library — thumbnails, short silent previews of your
videos, metadata, an upload queue, and a record of files you have deleted so they are not
re-uploaded. All of it lives in
the app's private storage, and all of it is removed when you uninstall the app or clear
its data.

If your server publishes detailed map data, the app also keeps the pieces it has
downloaded for the areas your photos were taken in, so it can name places offline. Since
these say roughly where you have been, a piece unused for 90 days is deleted
automatically, all of it is deleted when you sign out, and Settings › Storage shows how
much there is and can delete it.

## Children

Archivist is not directed at children under 13.

## Changes to this policy

If this policy changes, the "Last updated" date above changes and the version history
at the end summarises what changed. This page always shows the current version.

## Contact

[EMAIL] — for questions about the app.

For questions about a specific server's data handling, contact whoever runs it. If
that's you, it's your call.

# Version history

- [DATE] — first published.

---

# Notes before publishing — not part of the policy

Delete this section before making the document public.

**Placeholders:** `[DATE]`, `[NAME]`, `[EMAIL]`.

**Publishing.** Play needs a public URL for this. Fill in the placeholders above,
delete this "Notes before publishing" section, and save the result as
`private/instance/privacy-policy.md` — `terraform apply` then publishes it as plain
text at `https://<domain>/privacy` on your own instance (`terraform/wellknown.tf`; see
`private/README.md`). That file is gitignored; nothing here gets committed with real
values filled in.

**This is the app policy, and it is deliberately narrow.** It covers software that
receives nothing. The separate obligations that come with *running an instance for other
people* are in `instance-privacy-policy.md`. Anyone running an instance for others needs
that one as well, and the two documents should not be merged.

**The account deletion URL doesn't go here.** Play does require one — see
`docs/play/delete-account.md`, submitted once by the author in Play Console's Data
Safety form. Unlike everything else in this file, it isn't filled in per operator: there
is one Play listing but many self-hosted instances, so the page is deliberately generic
rather than pointing at any one deployment. The in-app account deletion it describes
still exists and is the real mechanism.

**Controller identity.** The author is named as a software supplier rather than a
controller, so a role address (`privacy@…`) on your own domain is enough. This is a much
lighter obligation than the previous, service-operator framing.

**Self-hosting is what makes this policy strong**, and it can be stated confidently.
"The author receives nothing" is unusual and true. Don't hedge it into vagueness.

**Revise this policy if any of the following happen:**

| Change | What breaks |
| --- | --- |
| Adding crash reporting or analytics of any kind | "The app sends nothing to the author" — the single strongest claim here |
| An update server, licence check, or version ping | Same |
| A default or fallback server address | "The app has no default server" |
| Rekognition, or any server-side pixel processing | "Your server stores ciphertext it cannot decrypt" |
| Precise coordinates readable on the server, or geocoding via an online service | "The exact location is uploaded encrypted" and "No location is ever sent to a mapping or geocoding service" |

The first two are worth guarding carefully. A single analytics SDK, added casually,
invalidates the central claim of this document.

**Place-name data.** The GeoNames attribution that CC BY 4.0 requires, and the
OpenStreetMap attribution that ODbL requires for region packs, are on the app's About
screen. This policy has no licences section, so they aren't repeated here.

**How precise the readable place is.** With region packs, it can be a hamlet, within a few
hundred metres; single dwellings and farms are never used (design.md, "Location"). If a
change ever makes it finer than that, this policy's "approximate place" wording needs
revisiting.

**Keep aligned with `data-safety.md`.** Reviewers read both.
