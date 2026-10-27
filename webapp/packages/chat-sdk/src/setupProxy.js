const { createProxyMiddleware } = require('http-proxy-middleware');

module.exports = function (app) {
  app.use(
    '/honghu-wenshu/api',
    createProxyMiddleware({
      target: 'http://localhost:9080',
      changeOrigin: true,
    })
  );
  app.use(
    '/honghu-wenshu/openapi',
    createProxyMiddleware({
      target: 'http://localhost:9080',
      changeOrigin: true,
    })
  );
};
