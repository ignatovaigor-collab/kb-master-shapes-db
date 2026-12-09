Package `com.knowledgecoach.kb.inputprocessor.model`

## Purpose and scope
The data types of the canonical document. They are serialized to the `<code>_enriched.json` files, which the reference importer reads. The package has no pipeline logic.

## Class responsibilities

Class | What it owns

`CanonicalDocument` | Root object: metadata, objects, comments, relationships, HTML objects and the ground-truth rules.

`DocumentObject`, `ObjectType` | Structural objects (section, paragraph, table, row, cell and so on) with parent links and explicit order.

`Comment`, `CommentAnchor`, `CommentMarker` | Word comments, where they attach (object or text range), and the registry of comment authors. Authors such as "Rule" are functional markers, not people.

`TrackedChange` | Insertions, deletions and other tracked changes.

`Relationship` | Links between objects beyond parent and child.

`HtmlEnrichment` | CMS signals that exist only in the annotated HTML: UUIDs, row types, input controls, cross-references and section parts.

`HtmlDocumentObject` | A snapshot of one node in the source HTML DOM.

`DocumentMetadata` | Document-level metadata, such as values from the metadata sidecar.

## Package relationships

Package | Direction and purpose

`canonical` | **Caller.** Extractors build these objects and the serializer writes them.

`enrichment` | **Caller.** Holds a `CanonicalDocument` while processing one document.

## Contracts and failure behavior

- Field and JSON property names are the output format. Renaming one changes every enriched file and can break the importer.
- Do not add behavior that depends on the pipeline here. These classes only carry data.
