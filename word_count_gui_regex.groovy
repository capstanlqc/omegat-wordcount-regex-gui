import org.omegat.core.data.IProject
import org.omegat.core.data.SourceTextEntry
import org.omegat.core.data.ProtectedPart
import org.omegat.core.statistics.Statistics

import javax.swing.*
import java.awt.GridLayout
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

// ---------- Main workflow ----------

void runWordCount(IProject project, def console) {
    try {
        if (!project?.isProjectLoaded()) {
            console.println('No OmegaT project loaded. Script cancelled.')
            return
        }

        String root = project.projectProperties.projectRoot
        Map options = onEdt { selectSearchOptions() }
        if (options == null) {
            console.println('Script cancelled.')
            return
        }

        Map filters = prepareFilters(options)
        Pattern pattern = compileRegex(options.regex, options.caseSensitive)
        List results = processSegments(project, options, filters, pattern)
        Map summary = buildSummary(options)

        printResults(console, summary, results)
        File outFile = new File(root, 'regex_wordcount_ui_results.csv')
        exportCsv(outFile, summary, results)
        console.println('')
        console.println('CSV created at: ' + outFile.absolutePath)
    } catch (IllegalArgumentException e) {
        console.println('Invalid search options: ' + e.message)
    } catch (IOException e) {
        console.println('File error: ' + e.message)
    } catch (Exception e) {
        console.println('Script failed (' + e.class.simpleName + '): ' + e.message)
        // Preserve diagnostic details for unexpected errors.
        throw e
    }
}

// ---------- User interface ----------

// OmegaT scripts normally run off the Swing event dispatch thread.
// Only the dialogs run on the EDT; searching and writing stay on the script thread.
def onEdt(Closure action) {
    if (SwingUtilities.isEventDispatchThread()) {
        return action.call()
    }
    def result = null
    SwingUtilities.invokeAndWait({ result = action.call() } as Runnable)
    return result
}

Map selectSearchOptions() {
    def regexField = new JTextField(45)
    def caseSensitive = new JCheckBox('Case sensitive', false)

    Map fields = [
        Source:   new JCheckBox('Match in source', true),
        Target:   new JCheckBox('Match in target', false),
        Comments: new JCheckBox('Match in comments', false)
    ]
    Map statuses = [
        All:          new JCheckBox('All segments', true),
        Translated:   new JCheckBox('Translated segments only', false),
        Untranslated: new JCheckBox('Untranslated segments only', false)
    ]
    def authorField = new JTextField('')
    def changedAfterField = new JTextField('')
    def changedBeforeField = new JTextField('')
    def panel = new JPanel(new GridLayout(0, 1))

    panel.add(new JLabel('Regular expression:'))
    panel.add(regexField)
    panel.add(caseSensitive)
    panel.add(new JLabel('Where should the regex match?'))
    fields.values().each { panel.add(it) }
    panel.add(new JLabel('Which segment status should be counted?'))
    statuses.values().each { panel.add(it) }
    panel.add(new JLabel('Optional filters'))
    panel.add(new JLabel('Author contains:'))
    panel.add(authorField)
    panel.add(new JLabel('Changed after, yyyy-MM-dd:'))
    panel.add(changedAfterField)
    panel.add(new JLabel('Changed before, yyyy-MM-dd:'))
    panel.add(changedBeforeField)

    int choice = JOptionPane.showConfirmDialog(
        null, panel, 'OmegaT Regex Word Count Options',
        JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE
    )
    if (choice != JOptionPane.OK_OPTION) return null

    return [
        regex: regexField.text,
        caseSensitive: caseSensitive.isSelected(),
        fields: fields.findAll { key, box -> box.isSelected() }.keySet().toList(),
        statuses: statuses.findAll { key, box -> box.isSelected() }.keySet().toList(),
        author: authorField.text.trim(),
        changedAfter: changedAfterField.text.trim(),
        changedBefore: changedBeforeField.text.trim()
    ]
}

// ---------- Validate options and prepare filters ----------

Map prepareFilters(Map options) {
    if (!options.fields) throw new IllegalArgumentException('Select at least one match field.')
    if (!options.statuses) throw new IllegalArgumentException('Select at least one segment status.')

    LocalDate after = parseDate(options.changedAfter, 'Changed after')
    LocalDate before = parseDate(options.changedBefore, 'Changed before')
    if (after != null && before != null && after.isAfter(before)) {
        throw new IllegalArgumentException('Changed after must not be later than Changed before.')
    }

    ZoneId zone = ZoneId.systemDefault()
    return [
        authorLower: options.author.toLowerCase(),
        afterMillis: after == null ? null : after.atStartOfDay(zone).toInstant().toEpochMilli(),
        // The entire end date is included, even on a 23- or 25-hour day.
        beforeMillis: before == null ? null : before.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    ]
}

LocalDate parseDate(String text, String label) {
    if (!text) return null
    try {
        if (!(text ==~ /[0-9]{4}-[0-9]{2}-[0-9]{2}/)) {
            throw new DateTimeParseException('Expected yyyy-MM-dd', text, 0)
        }
        LocalDate date = LocalDate.parse(text)
        if (date.year == 0) throw new DateTimeParseException('Year must be positive', text, 0)
        return date
    } catch (DateTimeParseException e) {
        throw new IllegalArgumentException(label + ': invalid date "' + text + '". Use yyyy-MM-dd.')
    }
}

long epochToMillis(long value) {
    // Retain the original tolerance for second-based timestamps.
    return value < 100000000000L ? value * 1000L : value
}

// ---------- Compile the search expression ----------

Pattern compileRegex(String expression, boolean caseSensitive) {
    // Do not trim: leading and trailing spaces can be part of a regex.
    if (!expression) throw new IllegalArgumentException('Enter a regular expression.')

    int flags = caseSensitive ? 0 : (Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
    try {
        return Pattern.compile(expression, flags)
    } catch (PatternSyntaxException e) {
        throw new IllegalArgumentException('Invalid regex: ' + e.description +
            ' (index ' + e.index + '). Check the search expression.', e)
    }
}

// ---------- Search and count ----------

List processSegments(IProject project, Map options, Map filters, Pattern pattern) {
    Map counters = [:]
    List results = []

    // All includes the translated/untranslated breakdown, without duplicate rows.
    List reportStatuses = options.statuses.contains('All') ?
        ['All', 'Translated', 'Untranslated'] : options.statuses

    // One independent counter per reported field/status pair, including zero-match rows.
    for (String field : options.fields) {
        counters[field] = [:]
        for (String status : reportStatuses) {
            Map counter = [
                field: field, status: status,
                segsIncl: 0L, wordsIncl: 0L,
                segsExcl: 0L, wordsExcl: 0L,
                seenKeys: new HashSet<String>()
            ]
            counters[field][status] = counter
            results.add(counter)
        }
    }

    // Determine applicable statuses once, not for each field of every entry.
    List translatedStatuses = reportStatuses.findAll { it != 'Untranslated' }
    List untranslatedStatuses = reportStatuses.findAll { it != 'Translated' }
    boolean filterByDate = filters.afterMillis != null || filters.beforeMillis != null

    for (def ste : project.allEntries) {
        String source = ste.getSrcText() ?: ''
        if (!source.trim()) continue

        def info = project.getTranslationInfo(ste)
        List activeStatuses = info?.isTranslated() ? translatedStatuses : untranslatedStatuses
        if (!activeStatuses) continue

        if (filters.authorLower) {
            String changer = info?.changer ?: ''
            if (!changer.toLowerCase().contains(filters.authorLower)) continue
        }
        if (filterByDate) {
            long rawDate = info?.changeDate ?: 0L
            if (rawDate <= 0L) continue
            long changeMillis = epochToMillis(rawDate)
            if (filters.afterMillis != null && changeMillis < filters.afterMillis) continue
            if (filters.beforeMillis != null && changeMillis >= filters.beforeMillis) continue
        }

        // Calculate native word count and uniqueness key once per matching entry.
        Integer sourceWords = null
        String uniquenessKey = null
        for (String field : options.fields) {
            String textToSearch
            switch (field) {
                case 'Source':   textToSearch = source; break
                case 'Target':   textToSearch = info?.translation ?: ''; break
                case 'Comments': textToSearch = ste.getComment() ?: ''; break
                default: throw new IllegalArgumentException('Unknown match field: ' + field)
            }
            if (!textToSearch.trim() || !pattern.matcher(textToSearch).find()) continue

            if (sourceWords == null) {
                sourceWords = Statistics.numberOfWords(source)
                uniquenessKey = segmentUniquenessKey(ste, source)
            }
            for (String status : activeStatuses) {
                addCount(counters[field][status], uniquenessKey, sourceWords)
            }
        }
    }
    return results
}

// Older OmegaT statistics calculate uniqueness using native protected-part replacements.
// Use the same rule for every supported version, without a version-specific fallback.
String segmentUniquenessKey(SourceTextEntry entry, String source) {
    String key = source
    for (ProtectedPart part : entry.getProtectedParts()) {
        key = key.replace(part.getTextInSourceSegment(),
                          part.getReplacementUniquenessCalculation())
    }
    return key
}

void addCount(Map counter, String uniquenessKey, int words) {
    counter.segsIncl++
    counter.wordsIncl += words

    // Apply the protected-part-aware uniqueness rule independently within this counter.
    if (counter.seenKeys.add(uniquenessKey)) {
        counter.segsExcl++
        counter.wordsExcl += words
    }
}

// ---------- Shared report data ----------

Map buildSummary(Map options) {
    return [
        'Regular expression': options.regex,
        'Case sensitive': options.caseSensitive ? 'yes' : 'no',
        'Match fields': options.fields,
        'Segment status filters': options.statuses,
        'Author filter': options.author ?: '[none]',
        'Changed after': options.changedAfter ?: '[none]',
        'Changed before': options.changedBefore ?: '[none]',
        'Word count basis': 'SOURCE segments',
        'Project memory only': 'yes',
        'External TMs counted': 'no'
    ]
}

List resultValues(Map row) {
    return [row.field, row.status, row.segsIncl, row.wordsIncl, row.segsExcl, row.wordsExcl]
}

// ---------- Console output ----------

void printResults(def console, Map summary, List results) {
    console.println('')
    console.println('========== SEARCH SUMMARY ==========')
    summary.each { label, value ->
        if (value instanceof List) {
            console.println(label + ':')
            value.each { console.println(' - ' + it) }
            console.println('')
        } else {
            console.println(label + ': ' + value)
        }
    }
    console.println('====================================')
    console.println('')
    console.println('Results:')
    console.println('Match field | Status | Segments incl reps | Source words incl reps | Segments excl reps | Source words excl reps')
    results.each { console.println(resultValues(it).join(' | ')) }
}

// ---------- CSV output ----------

String csvEscape(String text) {
    if (text == null) return ''
    String clean = text.replace('\r', ' ').replace('\n', ' ')
    // Quote only when needed, preserving meaningful leading/trailing spaces.
    if (clean.contains(',') || clean.contains('"') || clean != clean.trim()) {
        return '"' + clean.replace('"', '""') + '"'
    }
    return clean
}

void writeCsvRow(Writer writer, List values) {
    List cells = values.collect { csvEscape(it?.toString()) }
    // Match the supplied CSV layout: eight columns, including empty padding.
    while (cells.size() < 8) cells.add('')
    writer.write(cells.join(',') + '\r\n')
}

void exportCsv(File outFile, Map summary, List results) {
    try {
        // Same filename and overwrite behavior; withWriter closes the writer even on failure.
        outFile.withWriter('UTF-8') { writer ->
            writer.write('\uFEFF')  // UTF-8 BOM for Excel compatibility.
            writeCsvRow(writer, ['SEARCH SUMMARY'])
            summary.each { label, value ->
                String text = value instanceof List ? value.join(' | ') : value.toString()
                writeCsvRow(writer, [label, text])
            }
            writeCsvRow(writer, [])
            writeCsvRow(writer, ['Match field', 'Status', 'Segments including repetitions',
                'Source words including repetitions', 'Segments excluding repetitions',
                'Source words excluding repetitions'])

            // Show the match field only on the first row of each group.
            String previousField = null
            results.each { row ->
                List values = resultValues(row)
                if (row.field == previousField) values[0] = ''
                writeCsvRow(writer, values)
                previousField = row.field
            }
        }
    } catch (IOException e) {
        throw new IOException('Cannot write CSV: ' + outFile.absolutePath + ' (' + e.message + ')', e)
    }
}

// ---------- Entry point (OmegaT provides project and console) ----------

runWordCount(project, console)
