const { getDefaultConfig } = require('expo/metro-config');
const path = require('path');

const root = path.resolve(__dirname, '..');
const config = getDefaultConfig(__dirname);

// The library is a symlink to the repository root. Take its peer dependencies from the example,
// so that the app never contains two copies of React Native.
config.watchFolders = [root];
config.resolver.nodeModulesPaths = [path.join(__dirname, 'node_modules')];
config.resolver.blockList = [new RegExp(`^${path.join(root, 'node_modules')}/(react|react-native|expo)/.*`)];

module.exports = config;
