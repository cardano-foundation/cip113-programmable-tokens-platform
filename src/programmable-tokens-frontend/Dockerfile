# Multi-stage Dockerfile for CIP-113 Programmable Tokens Frontend
# Creates a standalone production build run directly by Node.js

# Stage 1: Dependencies
FROM node:20-alpine AS deps
WORKDIR /app

# Copy package files
COPY package.json package-lock.json ./

# Install dependencies
RUN npm ci

# Stage 2: Builder
FROM node:20-alpine AS builder
WORKDIR /app

# Copy dependencies from deps stage
COPY --from=deps /app/node_modules ./node_modules

# Copy source code
COPY . .
COPY --from=deployment-records protocol-bootstraps-*.json /programmable-tokens-offchain-java/src/main/resources/

# Ensure public directory exists (for static assets)
RUN mkdir -p public

# Build arguments for environment variables
ARG NEXT_PUBLIC_NETWORK=preview
ARG NEXT_PUBLIC_BLOCKFROST_API_KEY
ARG NEXT_PUBLIC_BLOCKFROST_URL
ARG NEXT_PUBLIC_API_BASE_URL
ARG NEXT_PUBLIC_BASE_URL
# Build-time only: lets a not-yet-deployed network build without a trusted CMTA catalog.
# See scripts/generate-trusted-registry-deployments.mjs — such an image must run with
# FLOW_SECURITY_TOKEN_ENABLED=false.
ARG ALLOW_NO_TRUSTED_DEPLOYMENT=false

# Set environment variables for build
ENV NEXT_PUBLIC_NETWORK=${NEXT_PUBLIC_NETWORK}
ENV NEXT_PUBLIC_BLOCKFROST_API_KEY=${NEXT_PUBLIC_BLOCKFROST_API_KEY}
ENV NEXT_PUBLIC_BLOCKFROST_URL=${NEXT_PUBLIC_BLOCKFROST_URL}
ENV NEXT_PUBLIC_API_BASE_URL=${NEXT_PUBLIC_API_BASE_URL}
ENV NEXT_PUBLIC_BASE_URL=${NEXT_PUBLIC_BASE_URL}
ENV ALLOW_NO_TRUSTED_DEPLOYMENT=${ALLOW_NO_TRUSTED_DEPLOYMENT}
ENV NODE_ENV=production

# Build the application
RUN npm run build

# Stage 3: Runner
FROM node:20-alpine AS runner
WORKDIR /app

# The standalone output carries its own traced node_modules and server.js; static assets and
# public/ are not part of it and are copied beside it, as Next.js documents.
COPY --from=builder /app/.next/standalone ./
COPY --from=builder /app/.next/static ./.next/static
COPY --from=builder /app/public ./public

# Create non-root user
RUN addgroup --system --gid 1001 nodejs && \
    adduser --system --uid 1001 nextjs && \
    chown -R nextjs:nodejs /app

# Switch to non-root user
USER nextjs

# Expose port
EXPOSE 3000

# Environment
ENV NODE_ENV=production
ENV PORT=3000
ENV HOSTNAME="0.0.0.0"

# Labels
LABEL org.opencontainers.image.title="CIP-113 Programmable Tokens Frontend"
LABEL org.opencontainers.image.description="Web interface for CIP-113 programmable tokens on Cardano"

# Health check
HEALTHCHECK --interval=30s --timeout=3s --start-period=10s --retries=3 \
  CMD node -e "require('http').get('http://localhost:3000', (r) => {if (r.statusCode !== 200) throw new Error(r.statusCode)})"

# Start the standalone server directly: no npm parent process holding memory beside Node.
CMD ["node", "server.js"]
