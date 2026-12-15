-- What each question code means, per form version. Filled from the AAP UI.
CREATE TABLE assessment_reporting.question (
    id               UUID        NOT NULL DEFAULT gen_random_uuid(),
    assessment_type  assessment_reporting.assessment_type NOT NULL,
    product_version  TEXT        NOT NULL,
    question_code    TEXT        NOT NULL,
    section          TEXT        NOT NULL,
    question_text    TEXT        NOT NULL,
    import_timestamp TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT question_pk PRIMARY KEY (id),
    CONSTRAINT question_uk UNIQUE (assessment_type, product_version, question_code)
);
