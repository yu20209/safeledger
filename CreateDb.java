import java.sql.*;

public class CreateDb {
    public static void main(String[] args) throws Exception {
        Class.forName("org.postgresql.Driver");
        try (Connection conn = DriverManager.getConnection(
                "jdbc:postgresql://127.0.0.1:5432/postgres", "postgres", "safeledger")) {
            Statement s = conn.createStatement();
            // Create safeledger user if not exists
            try {
                s.execute("CREATE USER safeledger WITH PASSWORD 'safeledger'");
                System.out.println("Created user safeledger");
            } catch (Exception e) {
                System.out.println("User safeledger may already exist: " + e.getMessage());
            }
            // Grant privileges
            s.execute("ALTER USER safeledger CREATEDB");
            // Check databases
            ResultSet rs = s.executeQuery("SELECT datname FROM pg_database WHERE datname IN ('safeledger_bank','safeledger_mcp')");
            boolean hasBank = false, hasMcp = false;
            while (rs.next()) {
                String n = rs.getString(1);
                if ("safeledger_bank".equals(n)) hasBank = true;
                if ("safeledger_mcp".equals(n)) hasMcp = true;
            }
            rs.close();
            if (!hasBank) {
                s.execute("CREATE DATABASE safeledger_bank OWNER safeledger");
                System.out.println("Created safeledger_bank");
            }
            if (!hasMcp) {
                s.execute("CREATE DATABASE safeledger_mcp OWNER safeledger");
                System.out.println("Created safeledger_mcp");
            }
            // Grant full access to both databases
            s.execute("GRANT ALL PRIVILEGES ON DATABASE safeledger_bank TO safeledger");
            s.execute("GRANT ALL PRIVILEGES ON DATABASE safeledger_mcp TO safeledger");
            // Grant schema permissions inside each DB
            s.execute("SET DATABASE TO safeledger_bank; GRANT ALL ON SCHEMA public TO safeledger; ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT ALL ON TABLES TO safeledger; ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT ALL ON SEQUENCES TO safeledger");
            s.execute("SET DATABASE TO safeledger_mcp; GRANT ALL ON SCHEMA public TO safeledger; ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT ALL ON TABLES TO safeledger; ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT ALL ON SEQUENCES TO safeledger");
            System.out.println("Granted schema permissions on public");
            s.close();
        }
        System.out.println("Done!");
    }
}
