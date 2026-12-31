// Full end-to-end run: chat, a real build task, independent verification of the
// placed blocks through the client's own world view, then /bot undo and a check
// that the blocks are gone again. Expects a local server on :25565 with
// ClaudeCraft installed and "Tester" opped.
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
const wait = (ms) => new Promise((r) => setTimeout(r, ms));

let lastBotChatAt = 0;
bot.on('message', (jsonMsg) => {
  const text = jsonMsg.toString();
  log('CHAT |', text);
  if (text.startsWith('<Claude>') || text.startsWith('[Claude]')) {
    lastBotChatAt = Date.now();
  }
});
bot.on('kicked', (r) => log('KICKED |', JSON.stringify(r)));
bot.on('error', (e) => log('ERROR |', e.message));

function waitForChat(regex, timeoutMs) {
  return new Promise((resolve) => {
    const timer = setTimeout(() => {
      bot.removeListener('message', handler);
      resolve(false);
    }, timeoutMs);
    const handler = (jsonMsg) => {
      if (regex.test(jsonMsg.toString())) {
        clearTimeout(timer);
        bot.removeListener('message', handler);
        resolve(true);
      }
    };
    bot.on('message', handler);
  });
}

function countStoneBricks() {
  const mcData = require('minecraft-data')(bot.version);
  return bot.findBlocks({
    matching: mcData.blocksByName.stone_bricks.id,
    maxDistance: 48,
    count: 100,
  });
}

bot.once('spawn', async () => {
  log('== spawned in world');
  await wait(2000);

  log('== TEST 1: chat trigger');
  bot.chat('@claude reply with a short greeting');
  log('   reply received:', await waitForChat(/\[Claude\]/, 90000));

  log('== TEST 2: /ask (cooldown applies, so wait a moment first)');
  await wait(4000);
  bot.chat('/ask what is 2+2? answer with just the number');
  log('   reply received:', await waitForChat(/\[Claude\]/, 90000));

  log('== TEST 3: /bot spawn');
  bot.chat('/bot spawn');
  log('   spawned:', await waitForChat(/Reporting for duty/, 15000));

  const before = countStoneBricks().length;
  log('   stone_bricks near player before the task:', before);

  log('== TEST 4: /bot task (build)');
  bot.chat('/bot task Build a 5x5 platform of STONE_BRICKS on the ground a few blocks away from Tester. Keep it simple - just the flat platform, nothing else.');
  lastBotChatAt = Date.now();

  // Wait until the bot has been quiet for 45s (task over) or 5 minutes total.
  const start = Date.now();
  while (Date.now() - start < 300000) {
    await wait(5000);
    if (Date.now() - lastBotChatAt > 45000) break;
  }

  log('== TEST 5: verify placed blocks');
  const found = countStoneBricks();
  log('   stone_bricks blocks found near player:', found.length);
  if (found.length > 0) {
    log('   sample positions:', found.slice(0, 5).map((p) => `${p.x},${p.y},${p.z}`).join('  '));
  }
  const built = found.length - before >= 20;

  log('== TEST 6: /bot undo');
  bot.chat('/bot undo');
  log('   reverted:', await waitForChat(/Reverted \d+ blocks/, 60000));
  await wait(2000);
  const after = countStoneBricks().length;
  log('   stone_bricks near player after undo:', after);
  const undone = after <= before;

  log('== TEST 7: cleanup');
  bot.chat('/bot status');
  await wait(2000);
  bot.chat('/claudecraft stats');
  await wait(2000);
  bot.chat('/bot despawn');
  await wait(2000);

  log('== RESULT:', built ? 'BUILD VERIFIED' : 'BUILD NOT FOUND', '|', undone ? 'UNDO VERIFIED' : 'UNDO INCOMPLETE');
  bot.quit();
  process.exit(built && undone ? 0 : 1);
});
