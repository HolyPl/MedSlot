package com.medslot.infrastructure.identity;
import com.medslot.infrastructure.database.DatabaseMigrations;
public final class InitializeTenant {
 public static void main(String[] args) {
  try {
   var ds=DatabaseMigrations.environmentDataSource();
   DatabaseMigrations.configure(ds,"medslot").migrate();
   ds.setCurrentSchema("medslot,public");
   var tenant=new IdentityService(ds).bootstrap(env("MEDSLOT_TENANT_KEY"),env("MEDSLOT_TENANT_NAME"),env("MEDSLOT_ADMIN_USERNAME"),env("MEDSLOT_ADMIN_PASSWORD"));
   System.out.println("Tenant ready: "+tenant.id());
  } catch(Exception failure) {System.err.println("Initialization failed; no credentials were changed. Check local inputs and database."); System.exit(1);}
 }
 private static String env(String name) {return System.getenv(name);}
}

