// ILogService.aidl
package com.gcammod.cameralogger;

interface ILogService {
    /** Starts capturing every diagnostic source into the given directory. */
    void start(String outputDir);

    /** Stops the capture and returns how many bytes were written. */
    long stop();

    /** Pushes a phantom-process limit and wake path so Termux survives app switches. */
    void protectTermux();

    /** Creates the Termux wake lock directory so its shell stays alive. */
    void keepAlive();

    /** Runs one privileged shell command and returns its combined output. */
    String exec(String command);
}
