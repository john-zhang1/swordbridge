-- Runtime-role privileges, re-applied by Flyway after every migrate (callback, not a versioned
-- migration), so they are always exactly this list. Runs as the owner (spring.flyway.user);
-- ${appRole} is the role the service connects as (spring.datasource.username).
--
-- The audit trail (plan 7.7) is append-only: the row trigger stops UPDATE and DELETE, but TRUNCATE
-- fires no row trigger and an owner can drop the trigger. So the runtime role owns nothing and
-- gets only SELECT and INSERT on deposit_event.
--
-- A NEW TABLE gets no access until it is added here: the integration tests run as the runtime role,
-- so a missing grant fails them.
DO $$
DECLARE
    app text := '${appRole}';
BEGIN
    IF app = current_user THEN
        -- one role for both: allowed only where deposit.audit.require-append-only=false (startup check)
        RAISE NOTICE 'runtime role is the owner (%): the audit trail is not protected against TRUNCATE', app;
        RETURN;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = app) THEN
        RAISE EXCEPTION 'runtime database role % does not exist (create it, see README "Database roles")', app;
    END IF;

    EXECUTE format('GRANT USAGE ON SCHEMA public TO %I', app);
    EXECUTE format('REVOKE ALL ON ALL TABLES IN SCHEMA public FROM %I', app);
    EXECUTE format('REVOKE ALL ON ALL SEQUENCES IN SCHEMA public FROM %I', app);

    EXECUTE format('GRANT SELECT, INSERT, UPDATE ON deposit TO %I', app);                 -- never deleted
    EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON deposit_file TO %I', app);
    EXECUTE format('GRANT SELECT, INSERT, DELETE ON target_pause TO %I', app);
    EXECUTE format('GRANT SELECT, INSERT ON deposit_event TO %I', app);                    -- append-only
    EXECUTE format('GRANT USAGE ON SEQUENCE deposit_event_id_seq TO %I', app);
END $$;
