-- ONR views over assessment_export, read from the parsed assessment JSON.
-- No enum types in the output ONR can't handle them.

CREATE VIEW assessment_reporting.assessment_vw AS
SELECT e.assessment_uuid,
       e.version_timestamp,
       e.oasys_set_pk,
       e.export_timestamp,
       e.assessment_type::varchar(100)                            AS assessment_type,
       e.product_version::varchar(100)                            AS product_version,
       (e.assessment ->> 'createdAt')::timestamp                  AS assessment_created,
       (e.assessment ->> 'updatedAt')::timestamp                  AS last_updated,
       (e.assessment ->> 'state')::varchar(100)                   AS state,
       (e.assessment ->> 'pathway')::varchar(100)                 AS pathway,
       (e.assessment -> 'createdBy' ->> 'userId')::varchar(108)   AS created_by,
       (e.assessment -> 'updatedBy' ->> 'userId')::varchar(108)   AS updated_by,
       (e.assessment -> 'offender' ->> 'crn')::varchar(100)       AS crn,
       (e.assessment -> 'offender' ->> 'nomisId')::varchar(100)   AS noms,
       (e.assessment -> 'offender' ->> 'pnc')::varchar(100)       AS pnc
FROM assessment_reporting.assessment_export e;

-- One row per answer
-- Answers from a collection item (e.g. a victim) gets an item id to
-- distinguish each collection item.
CREATE VIEW assessment_reporting.question_vw AS
SELECT e.assessment_uuid,
       e.version_timestamp,
       (q.question ->> 'section')::varchar(100)      AS section,
       (q.question ->> 'code')::varchar(100)         AS question_code,
       (q.question ->> 'text')::varchar(4000)        AS question_text,
       a.answer::varchar(4000)                       AS question_answer,
       (q.question ->> 'collection')::varchar(100)   AS collection_name,
       (q.question ->> 'itemId')::varchar(100)       AS collection_item_id
FROM assessment_reporting.assessment_export e
CROSS JOIN LATERAL jsonb_array_elements(e.assessment -> 'questions') AS q(question)
CROSS JOIN LATERAL jsonb_array_elements_text(q.question -> 'values') AS a(answer);

-- ONR gets the views only
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'oasys_national_reporting_user') THEN
        GRANT USAGE ON SCHEMA assessment_reporting TO oasys_national_reporting_user;
        GRANT SELECT ON
            assessment_reporting.assessment_vw,
            assessment_reporting.question_vw
        TO oasys_national_reporting_user;
    END IF;
END
$$;
