package com.beautica.config;

/**
 * Deploy settings set by hand in the Railway dashboard; Railway reads no file from this repo.
 * Changing a constant here means changing the Railway setting on staging AND prod too
 * (draining: service variable {@code RAILWAY_DEPLOYMENT_DRAINING_SECONDS}).
 */
final class RailwayDeploySettings {

    static final String HEALTHCHECK_PATH = "/actuator/health/deploy";
    static final int DRAINING_SECONDS = 295;

    private RailwayDeploySettings() {
    }
}
