// ILogService.aidl
package com.gcammod.cameralogger;

interface ILogService {
    /** Starts capturing every diagnostic source into the given directory. */
    void start(String outputDir);

    /** Stops the capture and returns how many bytes were written. */
    long stop();

    /** Grants this app its own runtime permissions and background exemptions. */
    void selfSetup();

    /** Keeps Termux alive (phantom-process killer, cached-app freezer, doze). */
    void protectTermux();

    /** True while a camera app has a live process (not just a resumed activity). */
    boolean isCameraRunning();

    /** Writes a PNG screenshot of the current screen to the given path. */
    void screenshot(String outputPath);

    /** Appends a timestamped event line to the capture's events.txt. */
    void appendEvent(String text);

    /** Runs one privileged shell command and returns its combined output. */
    String exec(String command);
}
