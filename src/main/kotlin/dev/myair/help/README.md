# help

## Overview

Built-in single-tab Help page inside IntelliJ IDEA (`myair-help://guide`) describing all My Air features organized into searchable categories and topics. Accessible from **Tools › My Air Help**.

## Interface

- `HelpContent.kt` (pure, no IDE dependencies): `HelpCategory`, `HelpTopic`, `HelpQuickAction`, `HelpColors`, `HELP_TOPICS`, `filterHelpTopics`, `groupHelpTopics`, `helpTopicHtml`.
- `HelpFiles.kt`: `HelpVirtualFile` (`SingleTabFile`), `HelpFileSystem` (`myair-help`), `HelpFiles`, `openHelp(project, topicId?)`, `OpenHelpAction` (`dev.myair.OpenHelp` in `plugin.xml`).
- `HelpEditor.kt`: `HelpEditorProvider`, `HelpEditor` (Master–Detail `OnePixelSplitter` with search field, categorized topic list, theme-aware HTML viewer, quick-action buttons, and Prev/Next topic navigation).

## Verification

- Run: `./gradlew test --tests 'dev.myair.help.*'`
