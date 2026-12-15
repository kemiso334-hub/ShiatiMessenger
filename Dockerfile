FROM node:24-alpine
WORKDIR /app
COPY server/package*.json ./
RUN npm ci --omit=dev
COPY server/server.js ./
EXPOSE 7860
CMD ["node", "server.js"]
