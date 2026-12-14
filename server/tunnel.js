const localtunnel = require('localtunnel');

async function run() {
  while (true) {
    try {
      const tunnel = await localtunnel({ port: 8787 });
      console.log('TUNNEL_URL=' + tunnel.url);
      await new Promise((resolve) => {
        tunnel.on('close', resolve);
        tunnel.on('error', resolve);
      });
    } catch (e) {
      console.error('TUNNEL_ERROR ' + e.message);
    }
    await new Promise((r) => setTimeout(r, 2000));
  }
}

run();
