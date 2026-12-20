# Announcements

WayOut can show a one-time dialogue on the main screen, like the
welcome dialogue, without a new release. The app reads
`announcements.json` in the repository root after connecting,
through the tunnel, at most once an hour. A new announcement
shows once per phone, in the app language, and never again
after it is dismissed.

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

## Fields

| Field | Needed | Meaning |
|---|---|---|
| `id` | yes | Unique name for this announcement, letters, digits, dot, dash and underscore. A phone that dismissed this id never sees it again, so a new message needs a new id. |
| `body_en` / `body_fa` / `body_zh` / `body_ru` | one of them | The message in English, Persian, Simplified Chinese or Russian. Plain text only. An `https` address written in the body is shown as a clickable link in the dialogue. A missing language falls back to English, then Persian, then the first language present. |
| `title_en` / `title_fa` / `title_zh` / `title_ru` | no | Dialogue title. Without one, the app shows its own Announcement title. |
| `link_url` | no | An `https` link. It opens only when the user taps the link button. |
| `link_label_en` / `link_label_fa` / `link_label_zh` / `link_label_ru` | no | Link button text. Without one, the app shows its own Open link text. |
| `expires_at` | no | A date like `2026-12-31`. The announcement shows through that date in UTC, then stops by itself. |
| `min_version` | no | Only versions at or above this one see it, for example `0.9.17-beta`. |
| `max_version` | no | Only versions at or below this one see it. To reach everyone older than a fix, set this to the last affected version. |

## Rules the app enforces

- One dialogue at a time. If several announcements are
  waiting, the newest, last in the list, shows first. The
  next one shows after it is dismissed.
- Dismissing by the button, the link, a tap outside, or the
  phone back button all count as seen. It never nags twice.
- Broken entries are skipped and a broken file is ignored, so
  a typo cannot break connecting. Keep the JSON valid anyway:
  a quick check is `python3 -m json.tool announcements.json`.
- Titles cap at 120 characters, bodies at 2000, link labels
  at 60. Longer text is cut, not rejected.
- Removing an entry stops it reaching phones that have not
  seen it yet. Phones that already dismissed it stay quiet
  either way.
