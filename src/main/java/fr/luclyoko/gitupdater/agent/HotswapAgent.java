package fr.luclyoko.gitupdater.agent;

import java.lang.instrument.Instrumentation;

/**
 * Agent Java ({@code -javaagent:plugins/GitUpdater/agent.jar}) : garde l'Instrumentation pour le hotswap.
 * Chargé avant le serveur, il ne doit dépendre de rien d'autre. Seul dans son jar : si le jar du plugin
 * était l'agent, il passerait dans le classpath système et Bukkit refuserait de charger GitUpdaterPlugin.
 */
public final class HotswapAgent {

    public static volatile Instrumentation inst;

    public static void premain(String args, Instrumentation instrumentation) {
        inst = instrumentation;
    }

    public static void agentmain(String args, Instrumentation instrumentation) {
        inst = instrumentation;
    }
}
