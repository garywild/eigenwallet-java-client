package eigenwallet.examples;

import eigenwallet.client.AsbHealth;

/** Everything that decides whether takers can trade with your ASB, plus whether a newer eigenwallet exists. */
public final class Health {

    private Health() {
    }

    public static void main(String[] args) {
        AsbHealth health = AsbHealth.check(Setup.rpc(), Setup.ASB_VERSION);
        System.out.print(health.report());
        System.exit(health.isHealthy() ? 0 : 1);
    }
}
