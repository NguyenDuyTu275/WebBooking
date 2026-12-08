# React app served by nginx, for the local full stack (docker-compose.yml at the repo root).
# Production is still built and hosted by Vercel; this image is not used there.

FROM node:22-alpine AS build
WORKDIR /app

# Dependencies first so this layer is reused until package-lock.json changes
COPY package.json package-lock.json ./
RUN npm ci --no-audit --no-fund

COPY . .
# .env.production points the support-chat WebSocket at Render. An empty value makes the app open /ws on the
# same origin, which nginx below forwards to the backend container.
ARG VITE_WS_URL=""
ENV VITE_WS_URL=${VITE_WS_URL}
RUN npm run build

FROM nginx:1.30-alpine
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /app/dist /usr/share/nginx/html
EXPOSE 80
