/**
 * Builds the reference database from an input build: import, routing, templates (shapes and anchors),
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
 */
package com.knowledgecoach.kb.shapes;
