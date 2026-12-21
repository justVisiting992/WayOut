# Announcements

WayOut can show a one-time dialogue on the main screen, like the
welcome dialogue, without a new release. The app reads
`announcements.json` in the repository root after connecting,
through the tunnel, at most once an hour, and keeps the fetched
file on the phone. A plain announcement shows after connecting;
an entry carrying an `action` shows before the user connects,
from that kept copy, and holds power until it is resolved. A
new announcement shows once per phone, in the app language,
and never again after it is dismissed.

## Push an announcement

Edit `announcements.json`, add an entry at the end of the list,
commit, and push to `main`. That is all. Installed apps pick
it up on a later connection, within about an hour of their
last check. Nothing is published and no version run is needed.

The file is public. Anyone can read exactly what was
announced. Never put anything private in it.

## Example

```json
{
  "announcements": [
    {
      "id": "2026-12-20-mci-note",
      "title_en": "MCI note",
      "title_fa": "یادداشت همراه اول",
      "body_en": "On MCI, keep the app updated. The newest version handles the current filtering best.",
      "body_fa": "روی همراه اول، برنامه را به‌روز نگه دارید. تازه‌ترین نسخه با فیلترینگ کنونی بهتر کنار می‌آید.",
      "link_url": "https://github.com/justVisiting992/WayOut/releases",
      "link_label_en": "Open releases",
      "link_label_fa": "باز کردن نسخه‌ها",
      "expires_at": "2026-12-31",
      "max_version": "0.9.16-beta"
    }
  ]
}
```

## Body formatting

The body uses the same markdown-lite styling as the release
notes. The title and the link label stay plain text.

| Write | Shows as |
|---|---|
| `## Heading` | A heading. One to six `#` characters, then a space. |
| `- item`, `* item`, `+ item` | A bullet. The marker needs a space after it. |
| `1. item` or `1) item` | A numbered item. |
| `**bold**` | **Bold** text. |
| `*italic*` or `_italic_` | *Italic* text. |
| `` `code` `` | Code text, for an address or a setting name. |
| `[label](https://example.com)` | A clickable link with your label. |
| `https://example.com` | A clickable link showing the address. |

In JSON, line breaks inside a body are written as `\n`. A
single line break stays a line break, so an announcement
written as plain text keeps its shape. A blank line starts a
new paragraph.

```json
{
  "announcements": [
    {
      "id": "2026-12-21-formatting-example",
      "title_en": "Formatting example",
      "body_en": "## Thank you\n\nWayOut is **free** and *open source*.\n\n- **Share it** with someone who needs it.\n- Keep `min_successful_connections` in mind when you write the file.\n\n1. Read the note.\n2. Tap Got it.\n\nMore at https://example.com, or use the button below."
    }
  ]
}
```

Rules the app enforces on styled bodies:

- Only `https` links become clickable, with a dotted host
  and no user info. An unsafe link, for example an `http`
  link or one carrying user info, shows as its label or as
  the plain address, never clickable. At most 10 links in a
  body become clickable, each at most 512 characters; the
  rest stay plain.
- HTML is never parsed. Tags show as literal text, so write
  markdown, not `<b>bold</b>`. Images are not rendered; image
  syntax shows its alt text as plain words.
- Malformed marks stay literal. An unclosed `**bold`, a mark
  with spaces inside its edges like `* italic *`, and marks
  split across lines show as written. Keep each mark on one
  line.
- Names with underscores are safe: `min_successful_connections`
  stays plain, because an underscore between word characters
  never opens or closes italic. Multiplication stays plain
  too: `2 * 3 * 4` is not italic. A line starting with
  `*italic*` is a paragraph, not a bullet, because a bullet
  marker needs a space after it.
- Older app versions show the body as plain text with the
  marks visible, and still make a bare `https` address
  clickable. Keep the message readable that way, or set
  `min_version` to the first version with styling when the
  marks would confuse.

## Donation announcement example

The shipped support note is the standing example: `action`
set to `donation`, `min_successful_connections` 10,
`dismiss_delay_seconds` 5, the donation dialogue's own title
and body in all four languages, and no link. It shows before
connecting once the phone has ten proven connections, with
Support and Not now buttons. The older shape below, a plain
announcement with a Donate link button, still works for a
non-blocking ask.

A ready shape for asking for support. It carries no donation
link or address on purpose: add `link_url` with the real
donation page before pushing, and change the `id` to a fresh
one. Without `link_url`, no Donate button shows, so do not
push the example as it stands. To put a donation address in
the body instead, write it in code marks on its own line so
it stands out, and check every character before pushing.

```json
{
  "announcements": [
    {
      "id": "donation-note-example",
      "title_en": "WayOut needs your support",
      "title_fa": "حمایت شما به ادامهٔ WayOut کمک می‌کند",
      "body_en": "## Thank you\n\nWayOut is **free**, and it stays free for everyone. If it helps you, your support keeps development and maintenance going.\n\n- **Share WayOut** with someone who needs it.\n- **Donate** if you can, with the button below.\n- **Report problems** and send feature requests in the Telegram channel.\n\n*Thank you for standing with WayOut.*",
      "body_fa": "## ممنونم\n\nWayOut **رایگان** است و برای همه رایگان می‌ماند. اگر این برنامه برایتان مفید بوده، حمایت شما کمک می‌کند توسعه و نگهداری آن ادامه پیدا کند.\n\n- **به اشتراک بگذارید:** WayOut را به کسی معرفی کنید که به آن نیاز دارد.\n- **حمایت مالی کنید:** اگر می‌توانید، با دکمهٔ زیر به صفحهٔ حمایت بروید.\n- **گزارش بدهید:** مشکل‌ها و پیشنهادها را در کانال تلگرام بفرستید.\n\n*از همراهی‌تان ممنونم.*",
      "link_label_en": "Donate",
      "link_label_fa": "حمایت مالی"
    }
  ]
}
```

Add the real page as one more field in the same entry: a
`link_url` field carrying the full `https` address of the
donation page. The button opens it only when tapped, and
tapping it dismisses the announcement like any other
dismissal. A bare `https` address in the body also works
and stays clickable without dismissing the dialogue, which
suits a long address the reader may want to open and then
come back from.

## Fields

| Field | Needed | Meaning |
|---|---|---|
| `id` | yes | Unique name for this announcement, letters, digits, dot, dash and underscore. A phone that dismissed this id never sees it again, so a new message needs a new id. |
| `body_en` / `body_fa` / `body_zh` / `body_ru` | one of them | The message in English, Persian, Simplified Chinese or Russian. It may carry the markdown-lite styling above. An `https` address written bare in the body is shown as a clickable link in the dialogue. A missing language falls back to English, then Persian, then the first language present. |
| `title_en` / `title_fa` / `title_zh` / `title_ru` | no | Dialogue title, plain text. Styling marks in a title show as written. Without one, the app shows its own Announcement title. |
| `link_url` | no | An `https` link. It opens only when the user taps the link button. |
| `link_label_en` / `link_label_fa` / `link_label_zh` / `link_label_ru` | no | Link button text, plain text. Without one, the app shows its own Open link text. |
| `expires_at` | no | A date like `2026-12-31`. The announcement shows through that date in UTC, then stops by itself. |
| `min_version` | no | Only versions at or above this one see it, for example `0.9.17-beta`. |
| `max_version` | no | Only versions at or below this one see it. To reach everyone older than a fix, set this to the last affected version. |
| `min_successful_connections` | no | The phone must have at least this many successful proven connections before the announcement may show. The Telegram channel invite uses `5`, so a new user is not greeted with a channel pitch at the first connection; it appears on the fifth. Absent means no gate. The camelCase spelling `minSuccessfulConnections` is accepted too. |
| `dismiss_delay_seconds` | no | Seconds the dialogue must stand visible before it can be dismissed or any link in it opens. The support note uses `5`, so it is read instead of reflex-tapped away: the dismiss button stands disabled wearing the countdown, and the link button, body links, a tap outside and the back button all wait with it. Absent means no delay. The camelCase spelling `dismissDelaySeconds` is accepted too. |
| `action` | no | An in-app action for the primary button. The only value today is `donation`: the entry becomes blocking and pre-connect, with a Support button that opens the donation dialogue and a Not now button under the dismiss delay. Any other value skips the entry whole. Absent means a plain announcement with Got it. A `link_url` on an action entry is not rendered; the action button holds the primary seat. |

## Rules the app enforces

- One dialogue at a time. If several announcements are
  waiting, the newest, last in the list, shows first. The
  next one shows after it is dismissed.
- The dialogue is a floating window like the settings menu,
  never fullscreen. Its height adjusts to the message: it
  grows to fit the whole announcement, stops at the settings
  menu height, and only then does the title and body scroll,
  with the buttons pinned below. Keep bodies short enough to
  read without scrolling where you can.
- Dismissing by the button, the link, a tap outside, or the
  phone back button all count as seen. It never nags twice.
- The dialogue panel wears the donation card's flowing glow:
  a primary into secondary into tertiary gradient travels
  slowly behind constant text, which wears the palette's
  onPrimary color so it stays readable in every theme and
  language. The flow runs only while the dialogue stands
  visible, freezes when dismissal begins or the app hides,
  and stands still when animators are off system-wide.
- `dismiss_delay_seconds` must be a whole number from 0 to
  60. A broken value (text, fraction, negative, over the
  cap, or both spellings disagreeing) skips the entry
  entirely; it never silently becomes no delay. Only time
  the dialogue stands visible counts: rotating resumes the
  countdown where it stood, and hiding the app pauses it
  instead of waiting it out. Older app versions do not know
  the field and ignore it, so they let the entry be
  dismissed at once; the delay binds only versions that
  recognize it.
- An `action` entry is blocking. It is fetched after
  connecting like everything else, kept on the phone, and
  shown before the next connection, at launch, with no
  fetch and nothing sent beside the tunnel. An entry first
  fetched while connected never stacks over that session;
  it meets the user before a later connection. While it
  stands unresolved, connecting is held on the main screen
  and on the Quick Settings tile, whose tap opens the app
  instead; disconnecting never waits. Support stands
  enabled from the first second, marks the announcement
  dismissed for good, and opens the donation dialogue with
  power still held; closing that dialogue returns to the
  main screen unblocked, and the announcement never
  returns. Not now dismisses it once the countdown ends.
  A tap outside and the back button cannot bypass either.
  It never stacks over the first-run notice, the update
  dialogue or any open panel: those hold the screen first,
  and a waiting update offer lands only after it resolves.
  Older app versions do not know the field and show the
  entry as a plain announcement after connecting.
- The support entry also rides bundled in the APK, merged
  under the last fetched file, so an existing user whose
  successful-connection count already stands at the
  threshold meets it before the first connection of the
  updated app, even though no fetch has carried the new
  entry to the phone yet. The counter and dismissed ids
  carry over untouched; only dismissing this entry's own
  id silences it. A fetched entry with the same id
  overrides the bundled one whole, wording, gate, delay,
  action and expiry included, so an expired copy retires
  it remotely. Removing it from the file does not withdraw
  the bundled seed, and a broken fetched copy leaves the
  seed standing.
- Broken entries are skipped and a broken file is ignored, so
  a typo cannot break connecting. Keep the JSON valid anyway:
  a quick check is `python3 -m json.tool announcements.json`.
- Titles cap at 120 characters, bodies at 2000, link labels
  at 60. Longer text is cut, not rejected. A cut that lands
  inside a styling mark leaves that mark literal, so keep
  styled bodies well under the cap.
- Removing an entry stops it reaching phones that have not
  seen it yet. Phones that already dismissed it stay quiet
  either way.
- The connection counter counts one per session, only when
  the connection is proven. Failed tries do not count, and
  exit switches, handovers and recovery inside one session
  do not recount. Disconnecting and reconnecting counts
  again. The count starts at zero in the first version that
  knows the field, since no earlier version recorded it:
  a phone that already dismissed an entry stays quiet, and
  a phone that has not seen a gated entry meets it after
  that many further proven connections.
- A gated entry does not block the queue. An older ungated
  announcement still shows first, and the gated one
  surfaces on the connection that reaches its threshold.
- `min_successful_connections` must be a whole number from
  0 to 10000. A broken value (text, fraction, negative,
  over the cap, or both spellings disagreeing) skips the
  entry entirely; it never silently becomes no gate.
- Older app versions do not know the field and ignore it,
  so they show a gated entry at once. The gate binds only
  versions that recognize it.
