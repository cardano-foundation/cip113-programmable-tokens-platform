import type { NextConfig } from "next";

const nextConfig: NextConfig = {
  // Self-contained server in .next/standalone: only the traced node_modules ship, and the
  // container runs `node server.js` directly instead of `npm start` (one process, not two).
  // Cuts image size and resident memory; see the runner stage of the Dockerfile.
  output: "standalone",
  // The tracer cannot see these reads: both routes build the path from process.cwd() at runtime,
  // so without this the SDK's bundled blueprint is missing from the standalone tree and the
  // routes answer 500 with ENOENT.
  outputFileTracingIncludes: {
    "/api/deployment/blueprint": ["./node_modules/@easy1staking/cip113-sdk-ts/blueprints/standard/**/*"],
    "/api/deployment/pin": ["./node_modules/@easy1staking/cip113-sdk-ts/blueprints/standard/**/*"],
  },
  webpack: (config) => {
    config.experiments = {
      ...config.experiments,
      asyncWebAssembly: true,
      layers: true,
    };

    config.output.environment = {
      ...config.output.environment,
      asyncFunction: true,
    };

    config.resolve.fallback = {
      ...config.resolve.fallback,
      fs: false,
      net: false,
      tls: false,
    };

    return config;
  },
};

export default nextConfig;
