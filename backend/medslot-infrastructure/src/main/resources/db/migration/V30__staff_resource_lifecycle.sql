-- A staff resource is a scheduling identity of the staff profile, not the login account.
-- A staff profile status/department change is a resource lifecycle change as well: bump the
-- resource version in the same transaction so existing snapshots/caches cannot keep using a
-- stale assignable resource. No resource row is deleted and no account/session is touched here.
CREATE FUNCTION bump_staff_resource_version() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    UPDATE staff_resource
       SET version = version + 1
     WHERE tenant_id = NEW.tenant_id
       AND staff_id = NEW.id;
    RETURN NEW;
END;
$$;

CREATE TRIGGER staff_member_lifecycle_bumps_resource
AFTER UPDATE OF active, department_id ON staff_member
FOR EACH ROW
WHEN (OLD.active IS DISTINCT FROM NEW.active
   OR OLD.department_id IS DISTINCT FROM NEW.department_id)
EXECUTE FUNCTION bump_staff_resource_version();
