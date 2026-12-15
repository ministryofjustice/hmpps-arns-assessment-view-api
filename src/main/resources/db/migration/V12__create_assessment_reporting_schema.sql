-- Schema for assessment exports from the AAP.
CREATE SCHEMA IF NOT EXISTS assessment_reporting;

-- Only SAN is ingested for now; add further types in future
CREATE TYPE assessment_reporting.assessment_type AS ENUM ('SAN');

CREATE TABLE assessment_reporting.assessment_export (
    assessment_uuid   UUID        NOT NULL, -- AAP assessment UUID
    version_timestamp TIMESTAMPTZ NOT NULL, -- "SAN Version Number" returned to OASys
    oasys_set_pk      BIGINT      NOT NULL, -- The OASys record we have associated with this assessment
    export_timestamp  TIMESTAMPTZ NOT NULL DEFAULT now(), -- Time the row was written
    assessment_type   assessment_reporting.assessment_type NOT NULL,
    product_version   VARCHAR(20) NOT NULL, -- AAP formVersion, e.g. "v2.0"
    assessment        JSONB       NOT NULL, -- Assessment JSON in human-readable format
    raw               JSONB       NOT NULL, -- Raw AAP data export
    CONSTRAINT assessment_export_pk PRIMARY KEY (assessment_uuid, version_timestamp)
);

CREATE INDEX assessment_export_oasys_set_pk_idx ON assessment_reporting.assessment_export (oasys_set_pk);

