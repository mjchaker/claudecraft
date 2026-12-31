// Smoke test of the command/chat wiring. Expects a local server on :25565 with
// ClaudeCraft installed and "Tester" opped (for /bot).
//
// MC_VERSION selects the protocol mineflayer speaks; it must match the server
// (or a ViaVersion-backed server). See README "Development & testing".
const mineflayer = require('mineflayer');

const bot = mineflayer.createBot({
  host: process.env.MC_HOST || 'localhost',
  port: Number(process.env.MC_PORT || 25565),
  username: 'Tester',
  version: process.env.MC_VERSION || '26.4.1',
});

const log = (...a) => console.log(new Date().toISOString().slice(11, 19), ...a);

bot.on('message', (jsonMsg) => log('CHAT |', jsonMsg.toString()));
bot.on('kicked', (r) => log('KICKED |', JSON.stringify(r)));
bot.on('error', (e) => log('ERROR |', e.message));

const wait = (ms) => new Promise((r) => setTimeout(r, ms));

bot.once('spawn', async () => {
  log('-- spawned in world');
  await wait(2000);

  log('-- test 1: chat trigger "@claude ..."');
  bot.chat('@claude hello, can you hear me?');
  await wait(8000);

  log('-- test 2: /ask command');
  bot.chat('/ask what is 2+2?');
  await wait(8000);

  log('-- test 3: /ask clear');
  bot.chat('/ask clear');
  await wait(2000);

  log('-- test 4: /bot spawn');
  bot.chat('/bot spawn');
  await wait(3000);

  log('-- test 5: /bot status');
  bot.chat('/bot status');
  await wait(2000);

  log('-- test 6: /bot task');
  bot.chat('/bot task build a 5x5 stone platform right next to you');
  await wait(15000);

  log('-- test 7: /bot status during/after task');
  bot.chat('/bot status');
  await wait(2000);

  log('-- test 8: /claudecraft stats');
  bot.chat('/claudecraft stats');
  await wait(2000);

  log('-- test 9: /bot despawn');
  bot.chat('/bot despawn');
  await wait(2000);

  log('-- done, disconnecting');
  bot.quit();
  process.exit(0);
});
