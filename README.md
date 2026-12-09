# omegat-wordcount-regex-gui

# OmegaT Regex Word Count

A lightweight Groovy script for OmegaT that counts source words and segments matching a regular expression. It uses OmegaT's native project and word-counting APIs and requires no additional libraries.

## Search options

| Option | Behavior |
| --- | --- |
| Regular expression | Enter a Java regular expression directly. |
| Case sensitive | Unchecked by default: Unicode-aware case-insensitive matching. Inline regex flags can override this setting. |
| Match in source, target or comments | Choose one or more searchable fields. Comments are the source entry comments exposed by OmegaT. |
| Segment status | All, Translated or Untranslated. Choosing All automatically reports the two status breakdowns. |
| Author contains | Optional, case-insensitive substring match against the stored last changer. |
| Changed after / before | Optional modification-date range in `yyyy-MM-dd` format. Both selected calendar dates are inclusive, using the local time zone. Entries without a valid modification timestamp are excluded when a date filter is active. |

## Results

The script prints a search summary and statistics to the OmegaT scripting console and creates `regex_wordcount_ui_results.csv` in the project root.

### Counting rules

- Words are always counted in the **source segment**, even when the regex matches the target or comments.
- A segment contributes once per matching field/status pair, regardless of the number of regex occurrences in that field.
- Repetitions are identified using OmegaT’s native segment uniqueness rules and calculated independently for each match field and translation status, within the filtered search results rather than across the entire project.
- For a given field, All inclusive counts equal the sum of Translated and Untranslated inclusive counts. Exclusive counts may not add up if the same source occurs in both categories.
- Results from different search fields overlap and should not be added together as a project-wide total.
- The script scans current project entries and their translation information. It does not independently search external TMs; translations already incorporated into the project can still be counted.
- Blank source segments and blank searchable fields are skipped.
