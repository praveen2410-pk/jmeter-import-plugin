package com.localtools.jmeter.importer;

/** Everything the user can tune in the import dialog (or on the command line). */
public final class ImportOptions {
    // Thread Group
    public int threads = 1;
    public int rampUp = 1;
    public int loops = 1;          // -1 = forever

    /** Replaces protocol/host/port of every request, e.g. https://test.example.com:8443/api. */
    public String baseUrl = "";

    public boolean addTimers;            // recorded waiting time -> Constant Timers (HAR)
    public long maxThinkTimeMs = 10000;  // cap for a single recorded wait
    public boolean addCookieManager;
    public boolean addHttpDefaults;
    public boolean addAssertions;        // Response Code assertions
    public boolean skipStatic;           // images, css, js, fonts ...
    public boolean groupByPage = true;   // HAR pages -> Transaction Controllers
    public boolean hostVariable;         // ${host} instead of hard-coded host names
    public boolean csvVariables;         // variables in a CSV Data Set Config instead of UDV
    public boolean followRedirects = true;

    // Postman scripts -> JSR223 Pre / Post Processors
    public boolean scripts;              // master switch
    public boolean scriptsPre = true;    // pre-request scripts
    public boolean scriptsTest = true;   // test scripts
    // GraphQL requests -> GraphQL HTTP Request sampler
    public boolean graphqlSampler = true;
}
