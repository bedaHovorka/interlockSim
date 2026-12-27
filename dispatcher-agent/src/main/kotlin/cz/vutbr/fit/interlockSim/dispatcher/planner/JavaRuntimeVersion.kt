/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

/**
 * The `java.runtime.version` of the running JVM, for [DispatcherRunSnapshot.javaRuntimeVersion] (Issue #1823).
 *
 * The jar's manifest field `Built-JDK` names the JVM that ran Gradle; this is the JVM that runs the simulation.
 */
fun currentJavaRuntimeVersion(): String? = System.getProperty("java.runtime.version")
