/**
 * Builds the reference database from an input build: import, lineage, routing, templates (shapes and anchors),
 * invariance, scope, recipes, bundles, then reproducibility check, validation and publish readiness.
 *
 * <p>Entry point is {@link com.knowledgecoach.kb.shapes.Main}; {@code PrepareBuild} makes the work copy of an
 * input build and {@code RoutingConfig} reads the titles and form-code prefixes from {@code KB_Config/routing.json}.
 * The {@code Reference*} classes are one stage each and share {@code InheritanceDatabase}, which owns the schema
 * migrations. The classes are kept in one package because the migration, runtime-support and manifest-expectation
 * helpers are package-private.</p>
 *
 * <p>{@code SqliteToAuroraCopier} is a separate, optional step: it copies all tables of the SQLite database into AWS
 * Aurora MySQL and is not part of {@code chain}.</p>
 *
 * <p>Details of single classes: every {@code InheritanceDatabase} connection enables foreign keys, WAL journaling and
 * a 60-second busy timeout. {@code ReferenceCorpusImporter} (step 11.5) inserts the objects of all documents of the input build before
 * the rules, so cross-document parameters bind without disabling foreign keys. {@code ReferenceRoutingBuilder}
 * (step 11.6) treats the relational corpus as authoritative and routes AID documents to a title-qualified collection.
 * {@code MetadataSidecarResolver} looks for {@code <file>.html.metadata.properties.xml} beside the HTML; if absent and an
 * ancestor folder is named {@code Html}, it mirrors the relative path under a sibling {@code Metadata} folder. Without
 * that fallback a package that splits Html and Metadata would silently enrich no metadata.</p>
 */
package com.knowledgecoach.kb.shapes;
