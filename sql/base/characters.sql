-- 
/*Table structure for table `account_achievement` */

DROP TABLE IF EXISTS `account_achievement`;

CREATE TABLE `account_achievement` (
  `account` int(10) unsigned NOT NULL,
  `guid` int(10) unsigned NOT NULL,
  `achievement` smallint(5) unsigned NOT NULL,
  `date` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`account`,`achievement`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `account_achievement` */


/*Table structure for table `account_achievement_progress` */

DROP TABLE IF EXISTS `account_achievement_progress`;

CREATE TABLE `account_achievement_progress` (
  `account` int(10) unsigned NOT NULL,
  `criteria` smallint(5) unsigned NOT NULL,
  `counter` bigint(20) unsigned NOT NULL,
  `date` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`account`,`criteria`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `account_achievement_progress` */


/*Table structure for table `account_battle_pet` */

DROP TABLE IF EXISTS `account_battle_pet`;

CREATE TABLE `account_battle_pet` (
  `id` bigint(20) unsigned NOT NULL DEFAULT '0',
  `accountId` int(10) unsigned NOT NULL DEFAULT '0',
  `species` smallint(5) unsigned NOT NULL DEFAULT '0',
  `nickname` varchar(16) NOT NULL DEFAULT '',
  `timestamp` int(10) unsigned NOT NULL DEFAULT '0',
  `level` tinyint(3) unsigned NOT NULL DEFAULT '1',
  `xp` smallint(5) unsigned NOT NULL DEFAULT '0',
  `health` smallint(5) unsigned NOT NULL DEFAULT '0',
  `maxHealth` smallint(5) unsigned NOT NULL DEFAULT '0',
  `power` smallint(5) unsigned NOT NULL DEFAULT '0',
  `speed` smallint(5) unsigned NOT NULL DEFAULT '0',
  `quality` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `breed` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `flags` smallint(5) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `account_battle_pet` */


/*Table structure for table `account_battle_pet_slots` */

DROP TABLE IF EXISTS `account_battle_pet_slots`;

CREATE TABLE `account_battle_pet_slots` (
  `accountId` int(10) unsigned NOT NULL DEFAULT '0',
  `slot1` bigint(20) unsigned NOT NULL DEFAULT '0',
  `slot2` bigint(20) unsigned NOT NULL DEFAULT '0',
  `slot3` bigint(20) unsigned NOT NULL DEFAULT '0',
  `flags` tinyint(3) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`accountId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `account_battle_pet_slots` */


/*Table structure for table `account_data` */

DROP TABLE IF EXISTS `account_data`;

CREATE TABLE `account_data` (
  `accountId` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Account Identifier',
  `type` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `time` int(10) unsigned NOT NULL DEFAULT '0',
  `data` blob NOT NULL,
  PRIMARY KEY (`accountId`,`type`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `account_data` */


/*Table structure for table `account_instance_times` */

DROP TABLE IF EXISTS `account_instance_times`;

CREATE TABLE `account_instance_times` (
  `accountId` int(10) unsigned NOT NULL,
  `instanceId` int(10) unsigned NOT NULL DEFAULT '0',
  `releaseTime` bigint(20) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`accountId`,`instanceId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `account_instance_times` */

/*Table structure for table `account_spell` */

DROP TABLE IF EXISTS `account_spell`;

CREATE TABLE `account_spell` (
  `account` int(10) unsigned NOT NULL DEFAULT '0',
  `spell` mediumint(8) unsigned NOT NULL DEFAULT '0',
  `active` tinyint(3) unsigned NOT NULL DEFAULT '1',
  `disabled` tinyint(3) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`account`,`spell`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `account_spell` */


/*Table structure for table `account_tutorial` */

DROP TABLE IF EXISTS `account_tutorial`;

CREATE TABLE `account_tutorial` (
  `accountId` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Account Identifier',
  `tut0` int(10) unsigned NOT NULL DEFAULT '0',
  `tut1` int(10) unsigned NOT NULL DEFAULT '0',
  `tut2` int(10) unsigned NOT NULL DEFAULT '0',
  `tut3` int(10) unsigned NOT NULL DEFAULT '0',
  `tut4` int(10) unsigned NOT NULL DEFAULT '0',
  `tut5` int(10) unsigned NOT NULL DEFAULT '0',
  `tut6` int(10) unsigned NOT NULL DEFAULT '0',
  `tut7` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`accountId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `account_tutorial` */


/*Table structure for table `addons` */

DROP TABLE IF EXISTS `addons`;

CREATE TABLE `addons` (
  `name` varchar(120) NOT NULL DEFAULT '',
  `crc` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Addons';

/*Data for the table `addons` */

insert  into `addons`(`name`,`crc`) values ('Blizzard_AchievementUI',1276933997),('Blizzard_ArchaeologyUI',1276933997),('Blizzard_ArenaUI',1276933997),('Blizzard_AuctionUI',1276933997),('Blizzard_AuthChallengeUI',1276933997),('Blizzard_BarbershopUI',1276933997),('Blizzard_BattlefieldMinimap',1276933997),('Blizzard_BindingUI',1276933997),('Blizzard_BlackMarketUI',1276933997),('Blizzard_Calendar',1276933997),('Blizzard_ChallengesUI',1276933997),('Blizzard_ClientSavedVariables',1276933997),('Blizzard_CombatLog',1276933997),('Blizzard_CombatText',1276933997),('Blizzard_CompactRaidFrames',1276933997),('Blizzard_CUFProfiles',1276933997),('Blizzard_DebugTools',1276933997),('Blizzard_EncounterJournal',1276933997),('Blizzard_GlyphUI',1276933997),('Blizzard_GMChatUI',1276933997),('Blizzard_GMSurveyUI',1276933997),('Blizzard_GuildBankUI',1276933997),('Blizzard_GuildControlUI',1276933997),('Blizzard_GuildUI',1276933997),('Blizzard_InspectUI',1276933997),('Blizzard_ItemAlterationUI',1276933997),('Blizzard_ItemSocketingUI',1276933997),('Blizzard_ItemUpgradeUI',1276933997),('Blizzard_LookingForGuildUI',1276933997),('Blizzard_MacroUI',1276933997),('Blizzard_MovePad',1276933997),('Blizzard_PetBattleUI',1276933997),('Blizzard_PetJournal',1276933997),('Blizzard_PVPUI',1276933997),('Blizzard_QuestChoice',1276933997),('Blizzard_RaidUI',1276933997),('Blizzard_ReforgingUI',1276933997),('Blizzard_StoreUI',1276933997),('Blizzard_TalentUI',1276933997),('Blizzard_TimeManager',1276933997),('Blizzard_TokenUI',1276933997),('Blizzard_TradeSkillUI',1276933997),('Blizzard_TrainerUI',1276933997),('Blizzard_VoidStorageUI',1276933997);

/*Table structure for table `armory_character_stats` */

DROP TABLE IF EXISTS `armory_character_stats`;

CREATE TABLE `armory_character_stats` (
  `guid` int(11) NOT NULL,
  `data` longtext NOT NULL,
  `item_level` smallint(5) unsigned DEFAULT NULL,
  `gear_score` smallint(5) unsigned DEFAULT NULL,
  `achievement_points` smallint(5) unsigned DEFAULT NULL,
  `save_date` int(11) DEFAULT NULL,
  PRIMARY KEY (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='World of Warcraft Armory table';

/*Data for the table `armory_character_stats` */

--
-- Table structure for table `auctionbidders`
--

DROP TABLE IF EXISTS `auctionbidders`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!40101 SET character_set_client = utf8 */;
CREATE TABLE `auctionbidders` (
  `id` int(10) unsigned NOT NULL DEFAULT '0',
  `bidderguid` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`id`,`bidderguid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Dumping data for table `auctionbidders`
--

--
-- Table structure for table `auctionhouse`
--

DROP TABLE IF EXISTS `auctionhouse`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!40101 SET character_set_client = utf8 */;
CREATE TABLE `auctionhouse` (
  `id` int(10) unsigned NOT NULL DEFAULT '0',
  `houseid` tinyint(3) unsigned NOT NULL DEFAULT '7',
  `itemguid` int(10) unsigned NOT NULL DEFAULT '0',
  `itemowner` int(10) unsigned NOT NULL DEFAULT '0',
  `buyoutprice` int(10) unsigned NOT NULL DEFAULT '0',
  `time` int(10) unsigned NOT NULL DEFAULT '0',
  `buyguid` int(10) unsigned NOT NULL DEFAULT '0',
  `lastbid` int(10) unsigned NOT NULL DEFAULT '0',
  `startbid` int(10) unsigned NOT NULL DEFAULT '0',
  `deposit` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`id`),
  UNIQUE KEY `item_guid` (`itemguid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Dumping data for table `auctionhouse`
--

/*Table structure for table `banned_addons` */

DROP TABLE IF EXISTS `banned_addons`;

CREATE TABLE `banned_addons` (
  `Id` int(10) unsigned NOT NULL AUTO_INCREMENT,
  `Name` varchar(255) NOT NULL,
  `Version` varchar(255) NOT NULL DEFAULT '',
  `Timestamp` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`Id`),
  UNIQUE KEY `idx_name_ver` (`Name`,`Version`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `banned_addons` */

/*Table structure for table `blackmarket_auctions` */

DROP TABLE IF EXISTS `blackmarket_auctions`;

CREATE TABLE `blackmarket_auctions` (
  `auctionId` int(10) unsigned NOT NULL DEFAULT '0',
  `templateId` int(10) unsigned NOT NULL DEFAULT '0',
  `startTime` int(10) unsigned NOT NULL DEFAULT '0',
  `endTime` int(10) unsigned NOT NULL DEFAULT '0',
  `currentBidder` int(10) unsigned NOT NULL DEFAULT '0',
  `currentBid` bigint(10) unsigned NOT NULL DEFAULT '0',
  `minIncrement` bigint(10) unsigned NOT NULL DEFAULT '0',
  `numBids` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`auctionId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `blackmarket_auctions` */

insert  into `blackmarket_auctions`(`auctionId`,`templateId`,`startTime`,`endTime`,`currentBidder`,`currentBid`,`minIncrement`,`numBids`) values (1,167,1636138067,1636230799,0,300000000,15000000,0),(2,196,1636138148,1636285975,0,300000000,15000000,0),(3,106,1636072294,1636146530,0,300000000,15000000,0),(4,145,1636138141,1636193642,0,600000000,30000000,0),(5,431,1636138193,1636296734,0,300000000,15000000,0),(6,499,1636049727,1636150813,0,15000000,750000,0),(7,101,1636138119,1636242768,0,30000,10000,0),(8,216,1636138096,1636211177,0,300000000,15000000,0),(9,48,1636138216,1636297819,0,300000000,15000000,0),(10,495,1636072354,1636230036,0,15000000,750000,0),(11,503,1636072379,1636216398,0,15000000,750000,0),(12,214,1636138177,1636190981,0,300000000,15000000,0);

/*Table structure for table `bugreport` */

DROP TABLE IF EXISTS `bugreport`;

CREATE TABLE `bugreport` (
  `id` int(10) unsigned NOT NULL AUTO_INCREMENT COMMENT 'Identifier',
  `type` longtext NOT NULL,
  `content` longtext NOT NULL,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Debug System';

/*Data for the table `bugreport` */

/*Table structure for table `calendar_events` */

DROP TABLE IF EXISTS `calendar_events`;

CREATE TABLE `calendar_events` (
  `id` bigint(20) unsigned NOT NULL DEFAULT '0',
  `creator` int(10) unsigned NOT NULL DEFAULT '0',
  `title` varchar(255) NOT NULL DEFAULT '',
  `description` varchar(255) NOT NULL DEFAULT '',
  `type` tinyint(1) unsigned NOT NULL DEFAULT '4',
  `dungeon` int(10) NOT NULL DEFAULT '-1',
  `eventtime` int(10) unsigned NOT NULL DEFAULT '0',
  `flags` int(10) unsigned NOT NULL DEFAULT '0',
  `time2` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `calendar_events` */

/*Table structure for table `calendar_invites` */

DROP TABLE IF EXISTS `calendar_invites`;

CREATE TABLE `calendar_invites` (
  `id` bigint(20) unsigned NOT NULL DEFAULT '0',
  `event` bigint(20) unsigned NOT NULL DEFAULT '0',
  `invitee` int(10) unsigned NOT NULL DEFAULT '0',
  `sender` int(10) unsigned NOT NULL DEFAULT '0',
  `status` tinyint(1) unsigned NOT NULL DEFAULT '0',
  `statustime` int(10) unsigned NOT NULL DEFAULT '0',
  `rank` tinyint(1) unsigned NOT NULL DEFAULT '0',
  `text` varchar(255) NOT NULL DEFAULT '',
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `calendar_invites` */

/*Table structure for table `channels` */

DROP TABLE IF EXISTS `channels`;

CREATE TABLE `channels` (
  `name` varchar(128) NOT NULL,
  `team` int(10) unsigned NOT NULL,
  `announce` tinyint(3) unsigned NOT NULL DEFAULT '1',
  `ownership` tinyint(3) unsigned NOT NULL DEFAULT '1',
  `password` varchar(32) DEFAULT NULL,
  `bannedList` text,
  `lastUsed` int(10) unsigned NOT NULL,
  PRIMARY KEY (`name`,`team`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Channel System';

/*Data for the table `channels` */

/*Table structure for table `character_account_data` */

DROP TABLE IF EXISTS `character_account_data`;

CREATE TABLE `character_account_data` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0',
  `type` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `time` int(10) unsigned NOT NULL DEFAULT '0',
  `data` blob NOT NULL,
  PRIMARY KEY (`guid`,`type`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_account_data` */


/*Table structure for table `character_achievement` */

DROP TABLE IF EXISTS `character_achievement`;

CREATE TABLE `character_achievement` (
  `guid` int(10) unsigned NOT NULL,
  `achievement` smallint(5) unsigned NOT NULL,
  `date` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`,`achievement`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_achievement` */


/*Table structure for table `character_achievement_progress` */

DROP TABLE IF EXISTS `character_achievement_progress`;

CREATE TABLE `character_achievement_progress` (
  `guid` int(10) unsigned NOT NULL,
  `criteria` smallint(5) unsigned NOT NULL,
  `counter` bigint(20) unsigned NOT NULL,
  `date` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`,`criteria`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_achievement_progress` */


/*Table structure for table `character_action` */

DROP TABLE IF EXISTS `character_action`;

CREATE TABLE `character_action` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0',
  `spec` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `button` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `action` int(10) unsigned NOT NULL DEFAULT '0',
  `type` tinyint(3) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`,`spec`,`button`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_action` */


/*Table structure for table `character_arena_stats` */

DROP TABLE IF EXISTS `character_arena_stats`;

CREATE TABLE `character_arena_stats` (
  `guid` int(10) NOT NULL,
  `slot` tinyint(3) NOT NULL,
  `matchMakerRating` smallint(5) NOT NULL,
  PRIMARY KEY (`guid`,`slot`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_arena_stats` */

/*Table structure for table `character_aura` */

DROP TABLE IF EXISTS `character_aura`;

CREATE TABLE `character_aura` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier',
  `slot` tinyint(3) unsigned NOT NULL,
  `caster_guid` bigint(20) unsigned NOT NULL DEFAULT '0' COMMENT 'Full Global Unique Identifier',
  `item_guid` bigint(20) unsigned NOT NULL DEFAULT '0',
  `spell` mediumint(8) unsigned NOT NULL DEFAULT '0',
  `effect_mask` int(10) unsigned NOT NULL DEFAULT '0',
  `recalculate_mask` int(10) unsigned DEFAULT '0',
  `stackcount` tinyint(3) unsigned NOT NULL DEFAULT '1',
  `maxduration` int(11) NOT NULL DEFAULT '0',
  `remaintime` int(11) NOT NULL DEFAULT '0',
  `remaincharges` tinyint(3) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`,`caster_guid`,`item_guid`,`spell`,`effect_mask`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Player System';

/*Data for the table `character_aura` */


/*Table structure for table `character_aura_effect` */

DROP TABLE IF EXISTS `character_aura_effect`;

CREATE TABLE `character_aura_effect` (
  `guid` int(10) unsigned NOT NULL,
  `slot` tinyint(3) unsigned NOT NULL,
  `effect` tinyint(3) unsigned NOT NULL,
  `base_amount` int(10) NOT NULL DEFAULT '0',
  `amount` int(10) NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`,`slot`,`effect`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_aura_effect` */


/*Table structure for table `character_banned` */

DROP TABLE IF EXISTS `character_banned`;

CREATE TABLE `character_banned` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier',
  `bandate` int(10) unsigned NOT NULL DEFAULT '0',
  `unbandate` int(10) unsigned NOT NULL DEFAULT '0',
  `bannedby` varchar(50) NOT NULL,
  `banreason` varchar(255) NOT NULL,
  `active` tinyint(3) unsigned NOT NULL DEFAULT '1',
  PRIMARY KEY (`guid`,`bandate`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Ban List';

/*Data for the table `character_banned` */

/*Table structure for table `character_battleground_data` */

DROP TABLE IF EXISTS `character_battleground_data`;

CREATE TABLE `character_battleground_data` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier',
  `instanceId` int(10) unsigned NOT NULL COMMENT 'Instance Identifier',
  `team` smallint(5) unsigned NOT NULL,
  `joinX` float NOT NULL DEFAULT '0',
  `joinY` float NOT NULL DEFAULT '0',
  `joinZ` float NOT NULL DEFAULT '0',
  `joinO` float NOT NULL DEFAULT '0',
  `joinMapId` smallint(5) unsigned NOT NULL DEFAULT '0' COMMENT 'Map Identifier',
  `taxiStart` int(10) unsigned NOT NULL DEFAULT '0',
  `taxiEnd` int(10) unsigned NOT NULL DEFAULT '0',
  `taxiPathPoint` smallint(5) unsigned NOT NULL,
  `mountSpell` mediumint(8) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Player System';

/*Data for the table `character_battleground_data` */


/*Table structure for table `character_battleground_random` */

DROP TABLE IF EXISTS `character_battleground_random`;

CREATE TABLE `character_battleground_random` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_battleground_random` */

/*Table structure for table `character_battleground_stats` */

DROP TABLE IF EXISTS `character_battleground_stats`;

CREATE TABLE `character_battleground_stats` (
  `guid` int(10) unsigned NOT NULL,
  `total_count` int(10) unsigned NOT NULL DEFAULT '0',
  `total_wins` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_battleground_stats` */

/*Table structure for table `character_battleground_weekend` */

DROP TABLE IF EXISTS `character_battleground_weekend`;

CREATE TABLE `character_battleground_weekend` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_battleground_weekend` */

/*Table structure for table `character_bonus_roll` */

DROP TABLE IF EXISTS `character_bonus_roll`;

CREATE TABLE `character_bonus_roll` (
  `guid` int(10) unsigned NOT NULL,
  `bonus_chance` float DEFAULT NULL,
  PRIMARY KEY (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_bonus_roll` */

/*Table structure for table `character_completed_challenges` */

DROP TABLE IF EXISTS `character_completed_challenges`;

CREATE TABLE `character_completed_challenges` (
  `guid` int(10) unsigned NOT NULL,
  `map` int(10) unsigned NOT NULL DEFAULT '0',
  `best_time` int(10) unsigned NOT NULL DEFAULT '0',
  `last_time` int(10) unsigned NOT NULL DEFAULT '0',
  `best_medal` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `best_medal_date` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`,`map`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_completed_challenges` */

/*Table structure for table `character_cuf_profiles` */

DROP TABLE IF EXISTS `character_cuf_profiles`;

CREATE TABLE `character_cuf_profiles` (
  `guid` int(10) unsigned NOT NULL COMMENT 'Character Guid',
  `id` tinyint(3) unsigned NOT NULL COMMENT 'Profile Id (0-4)',
  `name` varchar(12) NOT NULL COMMENT 'Profile Name',
  `frameHeight` smallint(5) unsigned NOT NULL DEFAULT '0' COMMENT 'Profile Frame Height',
  `frameWidth` smallint(5) unsigned NOT NULL DEFAULT '0' COMMENT 'Profile Frame Width',
  `sortBy` tinyint(3) unsigned NOT NULL DEFAULT '0' COMMENT 'Frame Sort By',
  `healthText` tinyint(3) unsigned NOT NULL DEFAULT '0' COMMENT 'Frame Health Text',
  `boolOptions` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Many Configurable Bool Options',
  `unk146` tinyint(3) unsigned NOT NULL DEFAULT '0' COMMENT 'Profile Unk Int8',
  `unk147` tinyint(3) unsigned NOT NULL DEFAULT '0' COMMENT 'Profile Unk Int8',
  `unk148` tinyint(3) unsigned NOT NULL DEFAULT '0' COMMENT 'Profile Unk Int8',
  `unk150` smallint(5) unsigned NOT NULL DEFAULT '0' COMMENT 'Profile Unk Int16',
  `unk152` smallint(5) unsigned NOT NULL DEFAULT '0' COMMENT 'Profile Unk Int16',
  `unk154` smallint(5) unsigned NOT NULL DEFAULT '0' COMMENT 'Profile Unk Int16',
  PRIMARY KEY (`guid`,`id`),
  KEY `index` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_cuf_profiles` */


/*Table structure for table `character_currency` */

DROP TABLE IF EXISTS `character_currency`;

CREATE TABLE `character_currency` (
  `guid` int(10) unsigned NOT NULL,
  `currency` smallint(5) unsigned NOT NULL,
  `total_count` int(10) unsigned NOT NULL,
  `week_count` int(10) unsigned NOT NULL,
  `season_count` int(10) unsigned NOT NULL,
  `flags` int(5) unsigned NOT NULL,
  PRIMARY KEY (`guid`,`currency`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_currency` */


/*Table structure for table `character_declinedname` */

DROP TABLE IF EXISTS `character_declinedname`;

CREATE TABLE `character_declinedname` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier',
  `genitive` varchar(15) NOT NULL DEFAULT '',
  `dative` varchar(15) NOT NULL DEFAULT '',
  `accusative` varchar(15) NOT NULL DEFAULT '',
  `instrumental` varchar(15) NOT NULL DEFAULT '',
  `prepositional` varchar(15) NOT NULL DEFAULT '',
  PRIMARY KEY (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_declinedname` */

/*Table structure for table `character_deserter` */

DROP TABLE IF EXISTS `character_deserter`;

CREATE TABLE `character_deserter` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0',
  `deserter_mod` tinyint(1) unsigned NOT NULL DEFAULT '0',
  `last_deserter_time` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_deserter` */

/*Table structure for table `character_equipmentsets` */

DROP TABLE IF EXISTS `character_equipmentsets`;

CREATE TABLE `character_equipmentsets` (
  `guid` int(10) NOT NULL DEFAULT '0',
  `setguid` bigint(20) NOT NULL AUTO_INCREMENT,
  `setindex` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `name` varchar(31) NOT NULL,
  `iconname` varchar(100) NOT NULL,
  `ignore_mask` int(11) unsigned NOT NULL DEFAULT '0',
  `item0` int(11) unsigned NOT NULL DEFAULT '0',
  `item1` int(11) unsigned NOT NULL DEFAULT '0',
  `item2` int(11) unsigned NOT NULL DEFAULT '0',
  `item3` int(11) unsigned NOT NULL DEFAULT '0',
  `item4` int(11) unsigned NOT NULL DEFAULT '0',
  `item5` int(11) unsigned NOT NULL DEFAULT '0',
  `item6` int(11) unsigned NOT NULL DEFAULT '0',
  `item7` int(11) unsigned NOT NULL DEFAULT '0',
  `item8` int(11) unsigned NOT NULL DEFAULT '0',
  `item9` int(11) unsigned NOT NULL DEFAULT '0',
  `item10` int(11) unsigned NOT NULL DEFAULT '0',
  `item11` int(11) unsigned NOT NULL DEFAULT '0',
  `item12` int(11) unsigned NOT NULL DEFAULT '0',
  `item13` int(11) unsigned NOT NULL DEFAULT '0',
  `item14` int(11) unsigned NOT NULL DEFAULT '0',
  `item15` int(11) unsigned NOT NULL DEFAULT '0',
  `item16` int(11) unsigned NOT NULL DEFAULT '0',
  `item17` int(11) unsigned NOT NULL DEFAULT '0',
  `item18` int(11) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`setguid`),
  UNIQUE KEY `idx_set` (`guid`,`setguid`,`setindex`),
  KEY `Idx_setindex` (`setindex`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_equipmentsets` */

/*Table structure for table `character_gifts` */

DROP TABLE IF EXISTS `character_gifts`;

CREATE TABLE `character_gifts` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0',
  `item_guid` int(10) unsigned NOT NULL DEFAULT '0',
  `entry` int(10) unsigned NOT NULL DEFAULT '0',
  `flags` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`item_guid`),
  KEY `idx_guid` (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_gifts` */

/*Table structure for table `character_glyphs` */

DROP TABLE IF EXISTS `character_glyphs`;

CREATE TABLE `character_glyphs` (
  `guid` int(10) unsigned NOT NULL,
  `spec` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `glyph1` smallint(5) unsigned DEFAULT '0',
  `glyph2` smallint(5) unsigned DEFAULT '0',
  `glyph3` smallint(5) unsigned DEFAULT '0',
  `glyph4` smallint(5) unsigned DEFAULT '0',
  `glyph5` smallint(5) unsigned DEFAULT '0',
  `glyph6` smallint(5) unsigned DEFAULT '0',
  PRIMARY KEY (`guid`,`spec`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_glyphs` */


/*Table structure for table `character_homebind` */

DROP TABLE IF EXISTS `character_homebind`;

CREATE TABLE `character_homebind` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier',
  `mapId` smallint(5) unsigned NOT NULL DEFAULT '0' COMMENT 'Map Identifier',
  `zoneId` smallint(5) unsigned NOT NULL DEFAULT '0' COMMENT 'Zone Identifier',
  `posX` float NOT NULL DEFAULT '0',
  `posY` float NOT NULL DEFAULT '0',
  `posZ` float NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Player System';

/*Data for the table `character_homebind` */


/*Table structure for table `character_instance` */

DROP TABLE IF EXISTS `character_instance`;

CREATE TABLE `character_instance` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0',
  `instance` int(10) unsigned NOT NULL DEFAULT '0',
  `permanent` tinyint(3) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`,`instance`),
  KEY `instance` (`instance`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_instance` */

/*Table structure for table `character_inventory` */

DROP TABLE IF EXISTS `character_inventory`;

CREATE TABLE `character_inventory` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier',
  `bag` int(10) unsigned NOT NULL DEFAULT '0',
  `slot` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `item` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Item Global Unique Identifier',
  PRIMARY KEY (`item`),
  UNIQUE KEY `guid` (`guid`,`bag`,`slot`),
  KEY `idx_guid` (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Player System';

/*Data for the table `character_inventory` */


/*Table structure for table `character_loot_lockout` */

DROP TABLE IF EXISTS `character_loot_lockout`;

CREATE TABLE `character_loot_lockout` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Character GUID',
  `entry` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Looted object entry',
  `difficulty` int(10) unsigned NOT NULL DEFAULT '7',
  `type` int(10) unsigned NOT NULL DEFAULT '0'
) ENGINE=MyISAM DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_loot_lockout` */

/*Table structure for table `character_pet` */

DROP TABLE IF EXISTS `character_pet`;

CREATE TABLE `character_pet` (
  `id` int(10) unsigned NOT NULL DEFAULT '0',
  `entry` int(10) unsigned NOT NULL DEFAULT '0',
  `owner` int(10) unsigned NOT NULL DEFAULT '0',
  `modelid` int(10) unsigned DEFAULT '0',
  `CreatedBySpell` mediumint(8) unsigned NOT NULL DEFAULT '0',
  `PetType` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `level` smallint(5) unsigned NOT NULL DEFAULT '1',
  `exp` int(10) unsigned NOT NULL DEFAULT '0',
  `Reactstate` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `name` varchar(21) NOT NULL DEFAULT 'Pet',
  `renamed` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `slot` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `curhealth` int(10) unsigned NOT NULL DEFAULT '1',
  `curmana` int(10) unsigned NOT NULL DEFAULT '0',
  `savetime` int(10) unsigned NOT NULL DEFAULT '0',
  `abdata` text,
  `specialization` smallint(3) NOT NULL DEFAULT '0',
  PRIMARY KEY (`id`),
  KEY `owner` (`owner`),
  KEY `idx_slot` (`slot`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Pet System';

/*Data for the table `character_pet` */


/*Table structure for table `character_pet_current` */

DROP TABLE IF EXISTS `character_pet_current`;

CREATE TABLE `character_pet_current` (
  `owner` int(10) unsigned NOT NULL,
  `pet_id` int(10) unsigned NOT NULL,
  PRIMARY KEY (`owner`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_pet_current` */


/*Table structure for table `character_pet_declinedname` */

DROP TABLE IF EXISTS `character_pet_declinedname`;

CREATE TABLE `character_pet_declinedname` (
  `id` int(10) unsigned NOT NULL DEFAULT '0',
  `owner` int(10) unsigned NOT NULL DEFAULT '0',
  `genitive` varchar(12) NOT NULL DEFAULT '',
  `dative` varchar(12) NOT NULL DEFAULT '',
  `accusative` varchar(12) NOT NULL DEFAULT '',
  `instrumental` varchar(12) NOT NULL DEFAULT '',
  `prepositional` varchar(12) NOT NULL DEFAULT '',
  PRIMARY KEY (`id`),
  KEY `owner_key` (`owner`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_pet_declinedname` */

/*Table structure for table `character_queststatus` */

DROP TABLE IF EXISTS `character_queststatus`;

CREATE TABLE `character_queststatus` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier',
  `quest` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Quest Identifier',
  `status` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `explored` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `timer` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`,`quest`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Player System';

/*Data for the table `character_queststatus` */


/*Table structure for table `character_queststatus_daily` */

DROP TABLE IF EXISTS `character_queststatus_daily`;

CREATE TABLE `character_queststatus_daily` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier',
  `quest` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Quest Identifier',
  `time` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`,`quest`),
  KEY `idx_guid` (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Player System';

/*Data for the table `character_queststatus_daily` */

/*Table structure for table `character_queststatus_monthly` */

DROP TABLE IF EXISTS `character_queststatus_monthly`;

CREATE TABLE `character_queststatus_monthly` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier',
  `quest` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Quest Identifier',
  PRIMARY KEY (`guid`,`quest`),
  KEY `idx_guid` (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Player System';

/*Data for the table `character_queststatus_monthly` */

/*Table structure for table `character_queststatus_objective` */

DROP TABLE IF EXISTS `character_queststatus_objective`;

CREATE TABLE `character_queststatus_objective` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0',
  `objectiveId` int(10) unsigned NOT NULL DEFAULT '0',
  `amount` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`objectiveId`,`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Table structure for table `character_queststatus_rewarded` */

DROP TABLE IF EXISTS `character_queststatus_rewarded`;

CREATE TABLE `character_queststatus_rewarded` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier',
  `quest` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Quest Identifier',
  `active` tinyint(10) unsigned NOT NULL DEFAULT '1',
  PRIMARY KEY (`guid`,`quest`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Player System';

/*Data for the table `character_queststatus_rewarded` */


/*Table structure for table `character_queststatus_seasonal` */

DROP TABLE IF EXISTS `character_queststatus_seasonal`;

CREATE TABLE `character_queststatus_seasonal` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier',
  `quest` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Quest Identifier',
  `event` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Event Identifier',
  PRIMARY KEY (`guid`,`quest`),
  KEY `idx_guid` (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Player System';

/*Data for the table `character_queststatus_seasonal` */

/*Table structure for table `character_queststatus_weekly` */

DROP TABLE IF EXISTS `character_queststatus_weekly`;

CREATE TABLE `character_queststatus_weekly` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier',
  `quest` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Quest Identifier',
  PRIMARY KEY (`guid`,`quest`),
  KEY `idx_guid` (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Player System';

/*Data for the table `character_queststatus_weekly` */

/*Table structure for table `character_reputation` */

DROP TABLE IF EXISTS `character_reputation`;

CREATE TABLE `character_reputation` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier',
  `faction` smallint(5) unsigned NOT NULL DEFAULT '0',
  `standing` float NOT NULL DEFAULT '0',
  `flags` smallint(5) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`,`faction`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Player System';

/*Data for the table `character_reputation` */


/*Table structure for table `character_research_digsites` */

DROP TABLE IF EXISTS `character_research_digsites`;

CREATE TABLE `character_research_digsites` (
  `guid` int(11) NOT NULL COMMENT 'Global Unique Identifier',
  `digsiteId` int(11) NOT NULL,
  `currentFindGUID` int(11) NOT NULL DEFAULT '0',
  `remainingFindCount` tinyint(3) NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`,`digsiteId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_research_digsites` */

/*Table structure for table `character_research_history` */

DROP TABLE IF EXISTS `character_research_history`;

CREATE TABLE `character_research_history` (
  `guid` int(11) NOT NULL COMMENT 'Global Unique Identifier',
  `projectId` int(11) NOT NULL,
  `researchCount` int(11) NOT NULL,
  `firstResearchTimestamp` int(11) NOT NULL,
  PRIMARY KEY (`guid`,`projectId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_research_history` */

/*Table structure for table `character_research_projects` */

DROP TABLE IF EXISTS `character_research_projects`;

CREATE TABLE `character_research_projects` (
  `guid` int(11) NOT NULL COMMENT 'Global Unique Identifier',
  `projectId` int(11) NOT NULL,
  PRIMARY KEY (`guid`,`projectId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_research_projects` */

/*Table structure for table `character_service` */

DROP TABLE IF EXISTS `character_service`;

CREATE TABLE `character_service` (
  `id` int(11) unsigned NOT NULL,
  `guid` int(10) unsigned NOT NULL DEFAULT '0',
  `service` int(10) unsigned NOT NULL DEFAULT '0',
  `data1` int(10) unsigned NOT NULL DEFAULT '0',
  `data2` int(10) unsigned NOT NULL DEFAULT '0',
  `data3` int(10) unsigned NOT NULL DEFAULT '0',
  `data4` text,
  `creation_date` int(11) unsigned NOT NULL,
  `execution_date` int(11) unsigned DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `guid` (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_service` */

/*Table structure for table `character_skills` */

DROP TABLE IF EXISTS `character_skills`;

CREATE TABLE `character_skills` (
  `guid` int(10) unsigned NOT NULL COMMENT 'Global Unique Identifier',
  `skill` smallint(5) unsigned NOT NULL,
  `value` smallint(5) unsigned NOT NULL,
  `max` smallint(5) unsigned NOT NULL,
  PRIMARY KEY (`guid`,`skill`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Player System';

/*Data for the table `character_skills` */


/*Table structure for table `character_social` */

DROP TABLE IF EXISTS `character_social`;

CREATE TABLE `character_social` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Character Global Unique Identifier',
  `friend` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Friend Global Unique Identifier',
  `flags` tinyint(3) unsigned NOT NULL DEFAULT '0' COMMENT 'Friend Flags',
  `note` varchar(48) NOT NULL DEFAULT '' COMMENT 'Friend Note',
  PRIMARY KEY (`guid`,`friend`,`flags`),
  KEY `friend` (`friend`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Player System';

/*Data for the table `character_social` */

/*Table structure for table `character_spell` */

DROP TABLE IF EXISTS `character_spell`;

CREATE TABLE `character_spell` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier',
  `spell` mediumint(8) unsigned NOT NULL DEFAULT '0' COMMENT 'Spell Identifier',
  `active` tinyint(3) unsigned NOT NULL DEFAULT '1',
  `disabled` tinyint(3) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`,`spell`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Player System';

/*Data for the table `character_spell` */


/*Table structure for table `character_spell_charges` */

DROP TABLE IF EXISTS `character_spell_charges`;

CREATE TABLE `character_spell_charges` (
  `guid` int(11) unsigned NOT NULL,
  `category` int(11) unsigned NOT NULL,
  `reset_time` bigint(20) unsigned NOT NULL,
  `used_charges` int(11) unsigned NOT NULL,
  PRIMARY KEY (`guid`,`category`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_spell_charges` */

/*Table structure for table `character_spell_cooldown` */

DROP TABLE IF EXISTS `character_spell_cooldown`;

CREATE TABLE `character_spell_cooldown` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier, Low part',
  `spell` mediumint(8) unsigned NOT NULL DEFAULT '0' COMMENT 'Spell Identifier',
  `item` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Item Identifier',
  `time` bigint(20) unsigned NOT NULL DEFAULT '0',
  `category_end` bigint(20) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`,`spell`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Table structure for table `character_stats` */

DROP TABLE IF EXISTS `character_stats`;

CREATE TABLE `character_stats` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier, Low part',
  `maxhealth` int(10) unsigned NOT NULL DEFAULT '0',
  `maxpower1` int(10) unsigned NOT NULL DEFAULT '0',
  `maxpower2` int(10) unsigned NOT NULL DEFAULT '0',
  `maxpower3` int(10) unsigned NOT NULL DEFAULT '0',
  `maxpower4` int(10) unsigned NOT NULL DEFAULT '0',
  `maxpower5` int(10) unsigned NOT NULL DEFAULT '0',
  `strength` int(10) unsigned NOT NULL DEFAULT '0',
  `agility` int(10) unsigned NOT NULL DEFAULT '0',
  `stamina` int(10) unsigned NOT NULL DEFAULT '0',
  `intellect` int(10) unsigned NOT NULL DEFAULT '0',
  `spirit` int(10) unsigned NOT NULL DEFAULT '0',
  `armor` int(10) unsigned NOT NULL DEFAULT '0',
  `resHoly` int(10) unsigned NOT NULL DEFAULT '0',
  `resFire` int(10) unsigned NOT NULL DEFAULT '0',
  `resNature` int(10) unsigned NOT NULL DEFAULT '0',
  `resFrost` int(10) unsigned NOT NULL DEFAULT '0',
  `resShadow` int(10) unsigned NOT NULL DEFAULT '0',
  `resArcane` int(10) unsigned NOT NULL DEFAULT '0',
  `blockPct` float unsigned NOT NULL DEFAULT '0',
  `dodgePct` float unsigned NOT NULL DEFAULT '0',
  `parryPct` float unsigned NOT NULL DEFAULT '0',
  `critPct` float unsigned NOT NULL DEFAULT '0',
  `rangedCritPct` float unsigned NOT NULL DEFAULT '0',
  `spellCritPct` float unsigned NOT NULL DEFAULT '0',
  `attackPower` int(10) unsigned NOT NULL DEFAULT '0',
  `rangedAttackPower` int(10) unsigned NOT NULL DEFAULT '0',
  `spellPower` int(10) unsigned NOT NULL DEFAULT '0',
  `resilience` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_stats` */

/*Table structure for table `character_talent` */

DROP TABLE IF EXISTS `character_talent`;

CREATE TABLE `character_talent` (
  `guid` int(10) unsigned NOT NULL,
  `spell` mediumint(8) unsigned NOT NULL,
  `spec` tinyint(3) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`,`spell`,`spec`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_talent` */

/*Table structure for table `character_void_storage` */

DROP TABLE IF EXISTS `character_void_storage`;

CREATE TABLE `character_void_storage` (
  `itemId` bigint(20) unsigned NOT NULL,
  `playerGuid` int(10) unsigned NOT NULL,
  `itemEntry` mediumint(8) unsigned NOT NULL,
  `slot` tinyint(3) unsigned NOT NULL,
  `creatorGuid` int(10) unsigned NOT NULL DEFAULT '0',
  `randomProperty` int(10) unsigned NOT NULL DEFAULT '0',
  `suffixFactor` int(10) unsigned NOT NULL DEFAULT '0',
  `upgradeId` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`itemId`),
  UNIQUE KEY `idx_player_slot` (`playerGuid`,`slot`),
  KEY `idx_player` (`playerGuid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `character_void_storage` */

/*Table structure for table `characters` */

DROP TABLE IF EXISTS `characters`;

CREATE TABLE `characters` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier',
  `account` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Account Identifier',
  `name` varchar(12) DEFAULT NULL,
  `slot` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `race` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `class` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `gender` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `level` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `xp` int(10) unsigned NOT NULL DEFAULT '0',
  `money` bigint(20) unsigned NOT NULL DEFAULT '0',
  `playerBytes` int(10) unsigned NOT NULL DEFAULT '0',
  `playerBytes2` int(10) unsigned NOT NULL DEFAULT '0',
  `playerFlags` int(10) unsigned NOT NULL DEFAULT '0',
  `position_x` float NOT NULL DEFAULT '0',
  `position_y` float NOT NULL DEFAULT '0',
  `position_z` float NOT NULL DEFAULT '0',
  `map` smallint(5) unsigned NOT NULL DEFAULT '0' COMMENT 'Map Identifier',
  `instance_id` int(10) unsigned NOT NULL DEFAULT '0',
  `instance_mode_mask` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `orientation` float NOT NULL DEFAULT '0',
  `taximask` text NOT NULL,
  `online` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `cinematic` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `totaltime` int(10) unsigned NOT NULL DEFAULT '0',
  `leveltime` int(10) unsigned NOT NULL DEFAULT '0',
  `logout_time` int(10) unsigned NOT NULL DEFAULT '0',
  `is_logout_resting` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `rest_bonus` float NOT NULL DEFAULT '0',
  `resettalents_cost` int(10) unsigned NOT NULL DEFAULT '0',
  `resettalents_time` int(10) unsigned NOT NULL DEFAULT '0',
  `talentTree` varchar(10) NOT NULL DEFAULT '0 0',
  `trans_x` float NOT NULL DEFAULT '0',
  `trans_y` float NOT NULL DEFAULT '0',
  `trans_z` float NOT NULL DEFAULT '0',
  `trans_o` float NOT NULL DEFAULT '0',
  `transguid` mediumint(8) unsigned NOT NULL DEFAULT '0',
  `extra_flags` smallint(5) unsigned NOT NULL DEFAULT '0',
  `stable_slots` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `at_login` smallint(5) unsigned NOT NULL DEFAULT '0',
  `zone` smallint(5) unsigned NOT NULL DEFAULT '0',
  `death_expire_time` int(10) unsigned NOT NULL DEFAULT '0',
  `taxi_path` text,
  `totalKills` int(10) unsigned NOT NULL DEFAULT '0',
  `todayKills` smallint(5) unsigned NOT NULL DEFAULT '0',
  `yesterdayKills` smallint(5) unsigned NOT NULL DEFAULT '0',
  `chosenTitle` int(10) unsigned NOT NULL DEFAULT '0',
  `watchedFaction` int(10) unsigned NOT NULL DEFAULT '0',
  `drunk` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `health` int(10) unsigned NOT NULL DEFAULT '0',
  `power1` int(10) unsigned NOT NULL DEFAULT '0',
  `power2` int(10) unsigned NOT NULL DEFAULT '0',
  `power3` int(10) unsigned NOT NULL DEFAULT '0',
  `power4` int(10) unsigned NOT NULL DEFAULT '0',
  `power5` int(10) unsigned NOT NULL DEFAULT '0',
  `latency` mediumint(8) unsigned NOT NULL DEFAULT '0',
  `speccount` tinyint(3) unsigned NOT NULL DEFAULT '1',
  `activespec` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `exploredZones` longtext,
  `equipmentCache` longtext,
  `knownTitles` longtext,
  `actionBars` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `grantableLevels` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `deleteInfos_Account` int(10) unsigned DEFAULT NULL,
  `deleteInfos_Name` varchar(12) DEFAULT NULL,
  `deleteDate` int(10) unsigned DEFAULT NULL,
  `lootspec` int(10) unsigned NOT NULL DEFAULT '0',
  `project_transfer` int(10) unsigned DEFAULT NULL,
  `project_original_cloned` int(10) unsigned DEFAULT NULL,
  `project_original_migrated` int(10) unsigned DEFAULT NULL,
  `project_original_realm_id` int(10) unsigned DEFAULT NULL,
  `project_original_guid` int(10) unsigned DEFAULT NULL,
  `project_clone_created` int(10) unsigned DEFAULT NULL,
  `project_clone_realm_id` int(10) unsigned DEFAULT NULL,
  `project_clone_guid` int(10) unsigned DEFAULT NULL,
  `project_migrant_created` int(10) unsigned DEFAULT NULL,
  `project_migrant_realm_id` int(10) unsigned DEFAULT NULL,
  `project_migrant_guid` int(10) unsigned DEFAULT NULL,
  `last_login` int(11) unsigned NOT NULL DEFAULT '0',
  `taxi_path_point` smallint(5) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`),
  KEY `idx_account` (`account`),
  KEY `idx_online` (`online`),
  KEY `idx_name` (`name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Player System';

/*Data for the table `characters` */


/*Table structure for table `corpse` */

DROP TABLE IF EXISTS `corpse`;

CREATE TABLE `corpse` (
  `corpseGuid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier',
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Character Global Unique Identifier',
  `posX` float NOT NULL DEFAULT '0',
  `posY` float NOT NULL DEFAULT '0',
  `posZ` float NOT NULL DEFAULT '0',
  `orientation` float NOT NULL DEFAULT '0',
  `mapId` smallint(5) unsigned NOT NULL DEFAULT '0' COMMENT 'Map Identifier',
  `phaseMask` int(10) unsigned NOT NULL DEFAULT '1',
  `displayId` int(10) unsigned NOT NULL DEFAULT '0',
  `itemCache` text NOT NULL,
  `bytes1` int(10) unsigned NOT NULL DEFAULT '0',
  `bytes2` int(10) unsigned NOT NULL DEFAULT '0',
  `flags` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `dynFlags` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `time` int(10) unsigned NOT NULL DEFAULT '0',
  `corpseType` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `instanceId` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Instance Identifier',
  PRIMARY KEY (`corpseGuid`),
  KEY `idx_type` (`corpseType`),
  KEY `idx_instance` (`instanceId`),
  KEY `idx_player` (`guid`),
  KEY `idx_time` (`time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Death System';

/*Data for the table `corpse` */

/*Table structure for table `creature_respawn` */

DROP TABLE IF EXISTS `creature_respawn`;

CREATE TABLE `creature_respawn` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier',
  `respawnTime` int(10) unsigned NOT NULL DEFAULT '0',
  `mapId` smallint(10) unsigned NOT NULL DEFAULT '0',
  `instanceId` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Instance Identifier',
  PRIMARY KEY (`guid`,`instanceId`),
  KEY `idx_instance` (`instanceId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Grid Loading System';

/*Data for the table `creature_respawn` */

insert  into `creature_respawn`(`guid`,`respawnTime`,`mapId`,`instanceId`) values (62769,1635979388,530,0),(62774,1635979388,530,0),(62775,1635979388,530,0),(62780,1635979388,530,0),(62781,1635979388,530,0),(64585,1635979388,530,0),(64616,1635979388,530,0),(64617,1635979388,530,0),(64653,1635979388,530,0),(64654,1635979388,530,0),(64661,1635979388,530,0),(64662,1635979388,530,0),(64664,1635979388,530,0),(64665,1635979388,530,0),(64669,1635979388,530,0),(64670,1635979388,530,0),(64671,1635979388,530,0),(64673,1635979388,530,0),(64675,1635979388,530,0),(64676,1635979388,530,0),(64677,1635979388,530,0),(64678,1635979388,530,0),(64679,1635979388,530,0),(64680,1635979388,530,0),(64682,1635979388,530,0),(64685,1635979388,530,0),(64688,1635979388,530,0),(64689,1635979388,530,0),(64697,1635979388,530,0),(64699,1635979388,530,0),(64700,1635979388,530,0),(64702,1635979388,530,0),(64705,1635979388,530,0),(64707,1635979388,530,0),(65690,1635979388,530,0),(65691,1635979388,530,0),(65699,1635979388,530,0),(65704,1635979388,530,0),(67068,1635979482,530,0),(69027,1635979482,530,0),(69132,1635979395,530,0),(69135,1635979395,530,0),(72412,1635979388,530,0),(74534,1635979395,530,0),(74553,1635979482,530,0),(75751,1635979527,571,0),(75753,1635979508,571,0),(75754,1635979508,571,0),(75757,1635979508,571,0),(75758,1635979508,571,0),(75759,1635979508,571,0),(75760,1635979508,571,0),(75761,1635979508,571,0),(75762,1635979527,571,0),(75810,1635979712,571,0),(75811,1635979712,571,0),(75812,1635979712,571,0),(75955,1635979712,571,0),(76039,1635979712,571,0),(76653,1635979712,571,0),(76654,1635979712,571,0),(76655,1635979712,571,0),(97823,1635979952,571,0),(97824,1635979952,571,0),(97825,1635979952,571,0),(97826,1635979952,571,0),(97827,1635979952,571,0),(97828,1635979952,571,0),(97829,1635979952,571,0),(97830,1635979952,571,0),(97831,1635979952,571,0),(97832,1635979952,571,0),(97833,1635979952,571,0),(97834,1635979952,571,0),(97835,1635979952,571,0),(97836,1635979952,571,0),(101206,1635979508,571,0),(101208,1635979666,571,0),(101209,1635979712,571,0),(101210,1635979666,571,0),(101213,1635979668,571,0),(101214,1635979728,571,0),(101218,1635979728,571,0),(101219,1635979668,571,0),(101222,1635979668,571,0),(101223,1635979728,571,0),(101224,1635979508,571,0),(101231,1635979728,571,0),(101233,1635979728,571,0),(101239,1635979728,571,0),(101242,1635979666,571,0),(101245,1635979666,571,0),(101248,1635979728,571,0),(101249,1635979508,571,0),(101250,1635979508,571,0),(101252,1635979666,571,0),(101253,1635979666,571,0),(101254,1635979666,571,0),(101255,1635979666,571,0),(101263,1635979666,571,0),(101264,1635979668,571,0),(101267,1635979668,571,0),(101268,1635979728,571,0),(101269,1635979666,571,0),(101270,1635979666,571,0),(101271,1635979666,571,0),(101272,1635979666,571,0),(101273,1635979666,571,0),(101274,1635979666,571,0),(101275,1635979666,571,0),(101276,1635979666,571,0),(101277,1635979666,571,0),(101416,1635979602,530,0),(101417,1635979602,530,0),(101433,1635979602,530,0),(103573,1635979508,571,0),(103586,1635979624,571,0),(103588,1635979508,571,0),(103589,1635979511,571,0),(103590,1635979508,571,0),(103593,1635979624,571,0),(103599,1635979642,571,0),(103601,1635979511,571,0),(103603,1635979624,571,0),(103604,1635979624,571,0),(103605,1635979508,571,0),(103610,1635979624,571,0),(103614,1635979624,571,0),(103617,1635979642,571,0),(103619,1635979511,571,0),(103622,1635979508,571,0),(103630,1635979508,571,0),(103631,1635979508,571,0),(103637,1635979624,571,0),(103638,1635979508,571,0),(103758,1635979720,571,0),(105908,1635979712,571,0),(105909,1635979712,571,0),(105910,1635979712,571,0),(105911,1635979712,571,0),(105918,1635979508,571,0),(105921,1635979508,571,0),(105923,1635979508,571,0),(105924,1635979614,571,0),(105926,1635979508,571,0),(105929,1635979508,571,0),(105931,1635979508,571,0),(105932,1635979508,571,0),(105933,1635979508,571,0),(105936,1635979508,571,0),(105938,1635979508,571,0),(105939,1635979508,571,0),(105941,1635979508,571,0),(105943,1635979508,571,0),(105945,1635979508,571,0),(105950,1635979508,571,0),(105952,1635979508,571,0),(105953,1635979614,571,0),(105964,1635979508,571,0),(105965,1635979508,571,0),(105966,1635979508,571,0),(105968,1635979508,571,0),(107057,1635979712,571,0),(107058,1635979712,571,0),(107059,1635979712,571,0),(107060,1635979712,571,0),(107061,1635979712,571,0),(107062,1635979712,571,0),(107063,1635979712,571,0),(107064,1635979712,571,0),(108796,1635979508,571,0),(108797,1635979508,571,0),(108805,1635979508,571,0),(108808,1635979508,571,0),(108822,1635979508,571,0),(108834,1635979508,571,0),(108837,1635979508,571,0),(108840,1635979508,571,0),(108851,1635979508,571,0),(108854,1635979508,571,0),(114243,1635979508,571,0),(139119,1635979527,571,0),(139131,1635979527,571,0),(139136,1635979527,571,0),(139139,1635979527,571,0),(139142,1635979527,571,0),(161937,1635979507,0,0),(165304,1635979508,0,0),(165458,1635979508,0,0),(165639,1635979508,0,0),(167665,1635979507,0,0),(167666,1635979507,0,0),(168095,1635979507,0,0),(168130,1635979507,0,0),(168140,1635979507,0,0),(168170,1635979507,0,0),(168193,1635979507,0,0),(168205,1635979507,0,0),(168208,1635979507,0,0),(168212,1635979507,0,0),(168215,1635979507,0,0),(168220,1635979507,0,0),(168221,1635979507,0,0),(168224,1635979507,0,0),(168227,1635979507,0,0),(168238,1635979507,0,0),(176326,1635979508,0,0),(185757,1635979508,0,0),(185770,1635979508,0,0),(185779,1635979508,0,0),(185784,1635979508,0,0),(185785,1635979508,0,0),(185791,1635979508,0,0),(185793,1635979508,0,0),(185806,1635979508,0,0),(185816,1635979508,0,0),(186686,1635979508,0,0),(186687,1635979508,0,0),(187078,1635979508,0,0),(187112,1635979508,0,0),(187125,1635979508,0,0),(187136,1635979508,0,0),(187143,1635979508,0,0),(187150,1635979508,0,0),(187152,1635979508,0,0),(187157,1635979508,0,0),(187158,1635979508,0,0),(187159,1635979508,0,0),(187161,1635979508,0,0),(187162,1635979508,0,0),(187165,1635979508,0,0),(187166,1635979508,0,0),(187167,1635979508,0,0),(187186,1635979508,0,0),(187200,1635979508,0,0),(187205,1635979508,0,0),(187233,1635979508,0,0),(187235,1635979508,0,0),(187236,1635979508,0,0),(187252,1635979508,0,0),(187265,1635979508,0,0),(187269,1635979638,0,0),(187270,1635979638,0,0),(187343,1635979508,0,0),(187607,1635979508,0,0),(187610,1635979508,0,0),(187623,1635979508,0,0),(189316,1635979508,0,0),(189357,1635979508,0,0),(189395,1635979508,0,0),(189429,1635979508,0,0),(189436,1635979508,0,0),(189456,1635979508,0,0),(189459,1635979508,0,0),(189461,1635979508,0,0),(189507,1635979508,0,0),(189512,1635979508,0,0),(189524,1635979508,0,0),(189525,1635979508,0,0),(189545,1635979508,0,0),(189558,1635979508,0,0),(189559,1635979508,0,0),(189572,1635979508,0,0),(189629,1635979508,0,0),(189631,1635979508,0,0),(189636,1635979508,0,0),(189638,1635979508,0,0),(189642,1635979508,0,0),(189643,1635979508,0,0),(189695,1635979508,0,0),(192519,1635979508,0,0),(192520,1635979801,0,0),(192521,1635979606,0,0),(192524,1635979638,0,0),(192831,1635979658,0,0),(192832,1635979638,0,0),(193015,1635979608,0,0),(193017,1635979658,0,0),(193120,1635979801,0,0),(193121,1635979658,0,0),(193122,1635979508,0,0),(193198,1635979608,0,0),(193240,1635979606,0,0),(193242,1635979508,0,0),(193267,1635979618,0,0),(193270,1635979606,0,0),(193290,1635979658,0,0),(193313,1635979606,0,0),(193325,1635979508,0,0),(193328,1635979608,0,0),(193329,1635979508,0,0),(193335,1635979618,0,0),(193336,1635979658,0,0),(193337,1635979658,0,0),(193340,1635979801,0,0),(193341,1635979606,0,0),(193342,1635979606,0,0),(193344,1635979508,0,0),(193347,1635979606,0,0),(193348,1635979638,0,0),(193349,1635979618,0,0),(193350,1635979801,0,0),(193354,1635979618,0,0),(193355,1635979618,0,0),(193356,1635979606,0,0),(193357,1635979606,0,0),(193360,1635979618,0,0),(193363,1635979658,0,0),(193364,1635979658,0,0),(193365,1635979658,0,0),(193367,1635979658,0,0),(193368,1635979618,0,0),(193369,1635979508,0,0),(193372,1635979658,0,0),(193376,1635979606,0,0),(193383,1635979606,0,0),(193384,1635979658,0,0),(193386,1635979618,0,0),(193389,1635979801,0,0),(193390,1635979618,0,0),(193392,1635979608,0,0),(193395,1635979658,0,0),(193400,1635980590,0,0),(193402,1635979618,0,0),(193403,1635979658,0,0),(193404,1635979608,0,0),(193412,1635979606,0,0),(193413,1635979608,0,0),(193417,1635979618,0,0),(193419,1635979606,0,0),(193420,1635979658,0,0),(193422,1635979608,0,0),(193425,1635979508,0,0),(193426,1635979638,0,0),(193430,1635979608,0,0),(193434,1635979508,0,0),(193437,1635979508,0,0),(193442,1635979608,0,0),(193443,1635979608,0,0),(193445,1635979606,0,0),(193448,1635979608,0,0),(193449,1635979638,0,0),(193469,1635979606,0,0),(193644,1635979618,0,0),(193645,1635979606,0,0),(193772,1635979618,0,0),(193778,1635979608,0,0),(193828,1635979618,0,0),(193835,1635979638,0,0),(193844,1635979606,0,0),(194127,1635979801,0,0),(194141,1635979638,0,0),(194158,1635979658,0,0),(194220,1635979608,0,0),(194221,1635979608,0,0),(194248,1635979618,0,0),(194272,1635979608,0,0),(194273,1635979608,0,0),(194284,1635979638,0,0),(194285,1635979638,0,0),(194287,1635979608,0,0),(194329,1635979608,0,0),(194350,1635979618,0,0),(194367,1635979608,0,0),(194422,1635979508,0,0),(194497,1635979658,0,0),(194569,1635979618,0,0),(194577,1635979608,0,0),(194612,1635979658,0,0),(194632,1635979618,0,0),(194646,1635979618,0,0),(194877,1635979508,1,0),(195504,1635979508,1,0),(195538,1635979508,1,0),(195539,1635979508,1,0),(195555,1635979508,1,0),(195561,1635979592,1,0),(195578,1636057723,1,0),(195579,1636057723,1,0),(195581,1635979508,1,0),(195583,1636057723,1,0),(195584,1635979508,1,0),(195587,1635979508,1,0),(195588,1635979515,1,0),(195591,1635979515,1,0),(195592,1635979515,1,0),(195593,1635979508,1,0),(195594,1636057723,1,0),(195596,1636057723,1,0),(195601,1636076723,1,0),(195602,1635979508,1,0),(195605,1635979508,1,0),(195607,1635979508,1,0),(195609,1635979508,1,0),(195616,1635979508,1,0),(195622,1635979508,1,0),(195623,1635979508,1,0),(195632,1635979508,1,0),(195633,1635979508,1,0),(195634,1635979508,1,0),(195635,1635979508,1,0),(195636,1635979508,1,0),(195638,1635979508,1,0),(195639,1635979508,1,0),(195640,1635979508,1,0),(195641,1635979508,1,0),(195645,1635979508,1,0),(195647,1635979508,1,0),(195648,1635979508,1,0),(195653,1635979508,1,0),(195659,1635979508,1,0),(195660,1635979508,1,0),(195666,1635979508,1,0),(195667,1635979508,1,0),(195668,1635979508,1,0),(195669,1635979508,1,0),(195670,1635979508,1,0),(195684,1635979508,1,0),(195685,1635979508,1,0),(195687,1635979508,1,0),(195690,1635979508,1,0),(195692,1635979508,1,0),(195693,1635979508,1,0),(195694,1635979508,1,0),(195695,1635979508,1,0),(195703,1635979508,1,0),(195707,1635979508,1,0),(195717,1635979508,1,0),(195719,1635979508,1,0),(195720,1635979508,1,0),(195733,1635979508,1,0),(195740,1635979508,1,0),(195743,1635979508,1,0),(195745,1635979508,1,0),(195747,1635979508,1,0),(195752,1635979508,1,0),(195753,1635979508,1,0),(195760,1635979508,1,0),(195761,1635979508,1,0),(195763,1635979508,1,0),(195764,1635979508,1,0),(195765,1635979508,1,0),(195766,1635979508,1,0),(195767,1635979508,1,0),(195771,1635979508,1,0),(195795,1635979508,1,0),(195812,1635979508,1,0),(195817,1635979508,1,0),(195819,1635979508,1,0),(195820,1635979508,1,0),(195821,1635979508,1,0),(195831,1635979508,1,0),(195838,1635979508,1,0),(195841,1635979508,1,0),(195843,1635979508,1,0),(195848,1635979508,1,0),(195851,1635979508,1,0),(196197,1635979508,0,0),(196208,1635979551,0,0),(196219,1635979551,0,0),(201190,1635979618,0,0),(201202,1635979508,0,0),(201204,1635979618,0,0),(201205,1635979508,0,0),(201226,1635979508,0,0),(201227,1635979618,0,0),(201228,1635979508,0,0),(201235,1635979618,0,0),(201241,1635979508,0,0),(201242,1635979508,0,0),(201243,1635979508,0,0),(201252,1635979508,0,0),(201258,1635980590,0,0),(201263,1635979508,0,0),(201264,1635979508,0,0),(201267,1635979508,0,0),(201271,1635979618,0,0),(201272,1636050114,0,0),(201275,1635979618,0,0),(201282,1635979618,0,0),(201286,1636050114,0,0),(201288,1635979618,0,0),(201296,1635979618,0,0),(201304,1635979618,0,0),(201306,1635979618,0,0),(201307,1635979508,0,0),(201308,1636051200,0,0),(201314,1635979508,0,0),(201315,1635979618,0,0),(201317,1635979618,0,0),(201322,1635979508,0,0),(201323,1635979618,0,0),(201325,1635979508,0,0),(201333,1635979618,0,0),(201338,1635979508,0,0),(204636,1635979508,1,0),(204690,1635979508,1,0),(204780,1635979508,1,0),(204827,1635979508,1,0),(204828,1635979508,1,0),(204843,1635979508,1,0),(204878,1635979508,1,0),(204885,1635979508,1,0),(204914,1635979508,1,0),(204918,1635979508,1,0),(204919,1635979508,1,0),(204921,1635979508,1,0),(204932,1635979508,1,0),(204933,1635979508,1,0),(204942,1635979508,1,0),(204949,1635979508,1,0),(205005,1635979508,1,0),(205007,1635979508,1,0),(205009,1635979730,1,0),(205010,1635979508,1,0),(205014,1635979508,1,0),(205031,1635979508,1,0),(205033,1636076722,1,0),(205034,1636076720,1,0),(205035,1636076717,1,0),(205038,1635979508,1,0),(205039,1635979508,1,0),(205043,1635979508,1,0),(205044,1635979508,1,0),(205045,1635979508,1,0),(205050,1636076723,1,0),(205056,1635979508,1,0),(205057,1635979508,1,0),(205059,1636076722,1,0),(205060,1636076719,1,0),(205061,1636076717,1,0),(205063,1635979508,1,0),(205065,1636076719,1,0),(205066,1635979508,1,0),(205072,1635979508,1,0),(205076,1635979508,1,0),(205082,1635979508,1,0),(205089,1636076727,1,0),(216648,1635979507,0,0),(216663,1635979507,0,0),(216939,1635979706,0,0),(217024,1635979507,0,0),(217030,1635979507,0,0),(217035,1635979507,0,0),(217037,1635979507,0,0),(217104,1635979507,0,0),(217115,1635979507,0,0),(217159,1635979507,0,0),(217165,1635979507,0,0),(217167,1635979507,0,0),(217227,1635979507,0,0),(217351,1635979507,0,0),(217355,1635979507,0,0),(217447,1635979507,0,0),(217516,1635979507,0,0),(217558,1635979507,0,0),(217950,1635979507,0,0),(218524,1635979507,0,0),(229693,1636075130,648,0),(229721,1636075133,648,0),(229737,1636075130,648,0),(229746,1636075134,648,0),(229752,1636075132,648,0),(229765,1636075127,648,0),(236721,1635979508,1,0),(236732,1635979508,1,0),(236739,1635979508,1,0),(236779,1635979508,1,0),(236780,1635979508,1,0),(236781,1635979508,1,0),(236812,1635979508,1,0),(236932,1635979508,1,0),(241703,1635979508,1,0),(241743,1635979508,1,0),(241774,1635979508,1,0),(241809,1635979508,1,0),(241829,1635979508,1,0),(241832,1635979508,1,0),(241833,1635979508,1,0),(241835,1635979508,1,0),(241839,1635979508,1,0),(241840,1635979508,1,0),(241843,1635979508,1,0),(241851,1635979508,1,0),(241863,1635979508,1,0),(241875,1635979508,1,0),(241876,1635979508,1,0),(241885,1635979508,1,0),(241894,1635979508,1,0),(241900,1635979508,1,0),(241909,1635979508,1,0),(241913,1635979508,1,0),(241914,1635979508,1,0),(241920,1635979508,1,0),(241921,1635979508,1,0),(241931,1635979508,1,0),(241932,1635979508,1,0),(241934,1635979508,1,0),(241937,1635979508,1,0),(241948,1635979508,1,0),(241949,1635979508,1,0),(241959,1635979508,1,0),(242015,1635979508,1,0),(242942,1635979508,1,0),(242968,1635979508,1,0),(243030,1635979508,1,0),(243143,1635979508,1,0),(243186,1635979508,1,0),(243187,1635979508,1,0),(243208,1635979508,1,0),(243226,1635979508,1,0),(243237,1635979508,1,0),(243247,1635979508,1,0),(243248,1635979592,1,0),(243261,1635979592,1,0),(243270,1635979508,1,0),(243271,1635979508,1,0),(243309,1635979508,1,0),(243321,1635979508,1,0),(243344,1635979508,1,0),(243346,1635979508,1,0),(243355,1635979508,1,0),(243365,1635979508,1,0),(243366,1635979508,1,0),(243396,1635979508,1,0),(243397,1635979508,1,0),(243398,1635979508,1,0),(243411,1635979616,1,0),(243412,1635979508,1,0),(243413,1635979508,1,0),(243421,1635979508,1,0),(243422,1636076735,1,0),(243431,1635979508,1,0),(243432,1635979508,1,0),(243433,1635979508,1,0),(243441,1635979508,1,0),(243451,1635979508,1,0),(243452,1635979508,1,0),(243469,1636076735,1,0),(243478,1636076735,1,0),(243480,1635979508,1,0),(243481,1635979508,1,0),(243492,1635979616,1,0),(243493,1635979508,1,0),(243495,1635979508,1,0),(243500,1636076735,1,0),(243501,1635979616,1,0),(243506,1635979508,1,0),(243514,1635979508,1,0),(243517,1636057723,1,0),(243521,1635979508,1,0),(243526,1635979508,1,0),(243528,1635979616,1,0),(243529,1636057723,1,0),(243531,1635979616,1,0),(243532,1635979508,1,0),(243535,1635979508,1,0),(243536,1636057723,1,0),(243537,1635979616,1,0),(243539,1635979508,1,0),(243547,1635979508,1,0),(243549,1636057723,1,0),(243554,1635979668,1,0),(243559,1635979668,1,0),(243561,1635979616,1,0),(243563,1635979508,1,0),(243566,1635979616,1,0),(243567,1635979508,1,0),(243570,1635979508,1,0),(243615,1635979508,1,0),(243620,1635979508,1,0),(243625,1635979508,1,0),(243630,1635979508,1,0),(243654,1635979508,1,0),(243667,1636057723,1,0),(243668,1635979508,1,0),(243746,1635979508,1,0),(243779,1635979508,1,0),(243783,1635979508,1,0),(244035,1635979592,1,0),(244056,1635979592,1,0),(244103,1635979592,1,0),(244115,1635979616,1,0),(244132,1635979616,1,0),(244133,1635979592,1,0),(244134,1635979616,1,0),(244135,1635979616,1,0),(244136,1635979592,1,0),(244137,1635979592,1,0),(244138,1635979592,1,0),(244139,1635979616,1,0),(244140,1635979616,1,0),(244300,1635979508,1,0),(244301,1635979508,1,0),(244361,1635979508,1,0),(244367,1635979508,1,0),(244376,1635979508,1,0),(244391,1635979508,1,0),(244394,1635979508,1,0),(244676,1635979508,1,0),(244777,1635979508,1,0),(244819,1635979508,1,0),(244820,1635979508,1,0),(244834,1635979508,1,0),(244835,1635979508,1,0),(244854,1635979508,1,0),(244876,1635979508,1,0),(244903,1635979508,1,0),(244917,1635979508,1,0),(245169,1635979508,1,0),(245249,1635979508,1,0),(245250,1635979508,1,0),(245274,1635979508,1,0),(245283,1635979508,1,0),(245295,1635979508,1,0),(245298,1635979508,1,0),(245302,1635979508,1,0),(245310,1635979508,1,0),(245312,1635979508,1,0),(245315,1635979508,1,0),(245323,1635979508,1,0),(245329,1635979508,1,0),(245335,1635979508,1,0),(245337,1635979508,1,0),(245339,1635979508,1,0),(245356,1635979508,1,0),(245383,1635979508,1,0),(245394,1635979508,1,0),(250678,1635979951,1,0),(250792,1635979951,1,0),(250805,1636076924,1,0),(250808,1635979951,1,0),(250810,1635979951,1,0),(250811,1635979951,1,0),(250812,1635979951,1,0),(250813,1635979951,1,0),(250816,1636076924,1,0),(250817,1635979730,1,0),(250818,1636076717,1,0),(250819,1635979951,1,0),(250820,1635979508,1,0),(250823,1636076717,1,0),(250824,1635979809,1,0),(250831,1636076924,1,0),(250832,1636076717,1,0),(250834,1635979730,1,0),(250835,1635979730,1,0),(250836,1635979508,1,0),(250837,1635979508,1,0),(250838,1635979730,1,0),(250840,1635979730,1,0),(250841,1635979508,1,0),(250842,1635979508,1,0),(250843,1635979809,1,0),(250844,1635979508,1,0),(250845,1635979730,1,0),(250847,1635979508,1,0),(250851,1635979508,1,0),(250855,1635979809,1,0),(250858,1635979508,1,0),(250863,1635979508,1,0),(250870,1635979508,1,0),(250871,1635979508,1,0),(250875,1635979809,1,0),(250876,1635979809,1,0),(250878,1635979508,1,0),(250879,1636076721,1,0),(250883,1635979508,1,0),(250895,1635979508,1,0),(250896,1635979508,1,0),(250910,1635979809,1,0),(250913,1635979508,1,0),(250961,1635979508,1,0),(250969,1636076718,1,0),(250992,1636076717,1,0),(250997,1636076718,1,0),(251000,1635979730,1,0),(251003,1635979508,1,0),(251007,1635979508,1,0),(251010,1636076719,1,0),(251011,1636076719,1,0),(251051,1635979508,1,0),(251061,1635979809,1,0),(251086,1635979951,1,0),(251087,1636076717,1,0),(251089,1635979951,1,0),(251091,1635979951,1,0),(251097,1636076920,1,0),(251102,1636076717,1,0),(251105,1636076717,1,0),(251109,1636076717,1,0),(251112,1636076924,1,0),(251113,1635979951,1,0),(251115,1636076717,1,0),(251116,1635979951,1,0),(251128,1635979951,1,0),(251130,1635979951,1,0),(251156,1635979951,1,0),(251157,1636076920,1,0),(251171,1635979951,1,0),(251177,1636076717,1,0),(251178,1636076717,1,0),(251179,1635979951,1,0),(251182,1635979951,1,0),(251183,1635979951,1,0),(251184,1636076924,1,0),(251199,1636076717,1,0),(251204,1636076717,1,0),(251207,1636076717,1,0),(251208,1636076717,1,0),(251209,1636076717,1,0),(251223,1636076717,1,0),(251225,1636076717,1,0),(251241,1636076717,1,0),(251246,1635979951,1,0),(251268,1636076717,1,0),(251272,1636076717,1,0),(251282,1636076924,1,0),(251365,1636076717,1,0),(251367,1636076717,1,0),(251368,1636076717,1,0),(251372,1636076717,1,0),(251373,1636076717,1,0),(251374,1635979508,1,0),(251375,1635979508,1,0),(251378,1635979508,1,0),(251380,1635979508,1,0),(251392,1636076717,1,0),(251393,1636076717,1,0),(251403,1636076717,1,0),(251404,1636076920,1,0),(251405,1636076717,1,0),(251408,1636076717,1,0),(251411,1636076717,1,0),(251412,1636076717,1,0),(251420,1636076717,1,0),(251432,1636076717,1,0),(251673,1636076924,1,0),(251836,1636076924,1,0),(251927,1636076924,1,0),(251947,1636076924,1,0),(251958,1636076924,1,0),(251959,1636076924,1,0),(251965,1636076924,1,0),(251966,1636076717,1,0),(251975,1636076924,1,0),(251977,1636076924,1,0),(251978,1636076924,1,0),(251980,1636076924,1,0),(251991,1636076924,1,0),(251999,1636076924,1,0),(252009,1636076717,1,0),(252011,1636076924,1,0),(252012,1636076924,1,0),(252019,1636076924,1,0),(252020,1636076924,1,0),(252037,1636076924,1,0),(252039,1636076924,1,0),(252041,1636076717,1,0),(252093,1635979508,1,0),(252221,1635979508,1,0),(252360,1635979508,1,0),(252989,1636076924,1,0),(253018,1636076924,1,0),(253019,1636076924,1,0),(253043,1636076924,1,0),(253092,1636076717,1,0),(253100,1636076717,1,0),(253131,1636076717,1,0),(253224,1636076717,1,0),(253233,1636076717,1,0),(253236,1636076717,1,0),(253242,1636076717,1,0),(253243,1636076717,1,0),(253278,1636076717,1,0),(253287,1636076717,1,0),(254100,1635979622,1,0),(254269,1635979622,1,0),(254451,1635979622,1,0),(255238,1635979622,1,0),(255268,1635979622,1,0),(255281,1635979622,1,0),(255283,1635979622,1,0),(255298,1635979622,1,0),(255299,1635979622,1,0),(255300,1635979622,1,0),(255303,1635979622,1,0),(255306,1635979622,1,0),(255307,1635979622,1,0),(255308,1635979622,1,0),(255309,1635979622,1,0),(255310,1635979622,1,0),(255312,1635979622,1,0),(255314,1635979622,1,0),(255349,1635979622,1,0),(255350,1635979622,1,0),(255352,1635979622,1,0),(260067,1635980071,1,0),(260311,1635979652,1,0),(260376,1635980071,1,0),(260441,1635979642,1,0),(260550,1635979642,1,0),(260554,1635979508,1,0),(260697,1635979660,1,0),(260709,1635979508,1,0),(260710,1635980071,1,0),(260711,1635980071,1,0),(261019,1635979642,1,0),(261035,1635979508,1,0),(261224,1635979642,1,0),(261283,1635979508,1,0),(261905,1635979660,1,0),(262102,1635979660,1,0),(262118,1635979508,1,0),(262125,1635980071,1,0),(262129,1635979642,1,0),(262131,1635979660,1,0),(262164,1635980071,1,0),(262174,1635979508,1,0),(262175,1635980071,1,0),(262194,1635979508,1,0),(262267,1635980071,1,0),(262274,1635979508,1,0),(262369,1635979761,1,0),(262426,1635979979,1,0),(262434,1635979979,1,0),(262472,1635979979,1,0),(262711,1635980011,1,0),(262722,1635979761,1,0),(262729,1635979724,1,0),(262737,1635980011,1,0),(262754,1635979761,1,0),(262755,1635979724,1,0),(262757,1635979743,1,0),(262766,1635980011,1,0),(262807,1635979724,1,0),(262825,1635979724,1,0),(262838,1635979724,1,0),(262844,1635979724,1,0),(262847,1635979761,1,0),(262871,1635980011,1,0),(262897,1635979761,1,0),(262945,1635979724,1,0),(262946,1635980011,1,0),(262948,1635980011,1,0),(263465,1635979761,1,0),(263525,1635979722,1,0),(263537,1635979722,1,0),(263543,1635979743,1,0),(263567,1635979722,1,0),(263568,1635979743,1,0),(263570,1635979761,1,0),(263572,1635979743,1,0),(263573,1635979722,1,0),(263577,1635979743,1,0),(263579,1635979724,1,0),(263583,1635979722,1,0),(263584,1635979743,1,0),(263592,1635979761,1,0),(263602,1635979761,1,0),(263606,1635979765,1,0),(263619,1635979722,1,0),(263631,1635979722,1,0),(263662,1635979722,1,0),(263724,1635979765,1,0),(263738,1635979722,1,0),(263847,1635979722,1,0),(263924,1635979702,1,0),(263928,1635979722,1,0),(263932,1635979722,1,0),(263953,1635979702,1,0),(263961,1635979702,1,0),(263964,1635979702,1,0),(263966,1635980051,1,0),(263970,1635979702,1,0),(263975,1635979722,1,0),(264047,1635979722,1,0),(264185,1635979702,1,0),(264380,1635979951,1,0),(264419,1635979785,1,0),(264420,1635979785,1,0),(264424,1635979785,1,0),(264437,1635979785,1,0),(264439,1635979785,1,0),(264443,1635979785,1,0),(264554,1635979951,1,0),(264588,1635979785,1,0),(264618,1635979765,1,0),(264671,1635979765,1,0),(264681,1635979765,1,0),(264686,1635979765,1,0),(264688,1635979765,1,0),(264696,1635979765,1,0),(264704,1635979765,1,0),(264712,1635979765,1,0),(264805,1635979765,1,0),(264807,1635979785,1,0),(264821,1635979765,1,0),(266003,1635979809,1,0),(266004,1635979809,1,0),(266122,1635979508,1,0),(266151,1635979508,1,0),(266164,1635979508,1,0),(266173,1635979508,1,0),(266191,1635979508,1,0),(266193,1635979508,1,0),(266195,1635979508,1,0),(266216,1635979508,1,0),(266259,1635979508,1,0),(266273,1635979508,1,0),(266274,1635979508,1,0),(266275,1635979508,1,0),(266277,1635979508,1,0),(266279,1635979508,1,0),(266284,1635979508,1,0),(266285,1635979508,1,0),(266292,1635979508,1,0),(269540,1635979702,1,0),(270096,1635979680,1,0),(270116,1635980051,1,0),(270117,1635979702,1,0),(270130,1635980051,1,0),(270139,1635979690,1,0),(270154,1635979702,1,0),(270155,1635979702,1,0),(270213,1635979702,1,0),(270571,1635979702,1,0),(272655,1635979702,1,0),(272658,1635979690,1,0),(272663,1635979702,1,0),(272666,1635980051,1,0),(273002,1635979508,1,0),(273260,1635979508,1,0),(273970,1635979508,1,0),(274004,1635979508,1,0),(274043,1635979508,1,0),(274048,1635979508,1,0),(274063,1635979508,1,0),(274095,1635979508,1,0),(277147,1635979738,1,0),(277148,1635979738,1,0),(277289,1635979626,1,0),(277311,1635979738,1,0),(277476,1635979738,1,0),(277503,1635979626,1,0),(277725,1635979626,1,0),(277928,1635979626,1,0),(278591,1635979626,1,0),(352325,1635979508,571,0),(352331,1635979508,571,0),(352336,1635979508,571,0),(352341,1635979508,571,0),(352342,1635979508,571,0),(352353,1635979508,571,0),(352379,1635979508,571,0),(352390,1635979508,571,0),(352391,1635979614,571,0),(352392,1635979728,571,0),(352408,1635979614,571,0),(352414,1635979614,571,0),(352415,1635979614,571,0),(352417,1635979728,571,0),(352419,1635979508,571,0),(352432,1635979508,571,0),(352438,1635979614,571,0),(352439,1635979614,571,0),(400000,1636075966,870,0),(400001,1636075966,870,0),(400003,1636075966,870,0),(400004,1636075966,870,0),(400005,1636075966,870,0),(400006,1636075966,870,0),(400007,1636075966,870,0),(400008,1636075966,870,0),(400009,1636075966,870,0),(400010,1636075966,870,0),(400011,1636075966,870,0),(400012,1636075966,870,0),(400013,1636075966,870,0),(500181,1636076614,870,0),(500191,1636076614,870,0),(500238,1636076614,870,0),(500309,1636076483,870,0),(500315,1636076483,870,0),(500318,1636076483,870,0),(500322,1636076483,870,0),(500323,1636076497,870,0),(500330,1636076483,870,0),(500335,1636076614,870,0),(500352,1636076614,870,0),(500355,1636076614,870,0),(500361,1636076614,870,0),(500363,1636076626,870,0),(500395,1636076618,870,0),(500417,1636076626,870,0),(500424,1636076483,870,0),(500427,1636075907,870,0),(500431,1636075907,870,0),(500434,1636075377,870,0),(500436,1636075907,870,0),(500437,1636075907,870,0),(500445,1636076495,870,0),(500461,1636076495,870,0),(500463,1636076483,870,0),(500477,1636076495,870,0),(500480,1636076494,870,0),(500484,1636076495,870,0),(500510,1636076483,870,0),(500527,1636076483,870,0),(500534,1636076614,870,0),(500555,1636076614,870,0),(500556,1636076614,870,0),(500601,1636076614,870,0),(500602,1636076614,870,0),(500875,1636076629,870,0),(500877,1636076626,870,0),(500881,1636076626,870,0),(501338,1636076626,870,0),(501340,1636076626,870,0),(501349,1636076626,870,0),(501484,1636075377,870,0),(501510,1636075377,870,0),(501552,1636075907,870,0),(501866,1636075907,870,0),(501972,1636076483,870,0),(502018,1636076483,870,0),(502019,1636076483,870,0),(502023,1636076483,870,0),(502058,1636076463,870,0),(502059,1636076463,870,0),(502060,1636076463,870,0),(502061,1636076463,870,0),(502062,1636076463,870,0),(502064,1636076463,870,0),(502066,1636076463,870,0),(502067,1636076463,870,0),(502068,1636076463,870,0),(502069,1636076463,870,0),(502070,1636076465,870,0),(502071,1636076465,870,0),(502072,1636076465,870,0),(502076,1636076465,870,0),(502077,1636076463,870,0),(502080,1636076463,870,0),(502082,1636076463,870,0),(502083,1636076463,870,0),(502084,1636076463,870,0),(502120,1636075907,870,0),(502127,1636075907,870,0),(502145,1636076624,870,0),(502148,1636076624,870,0),(502151,1636076624,870,0),(502155,1636076624,870,0),(502160,1636076624,870,0),(502163,1636076624,870,0),(502174,1636075907,870,0),(502176,1636076624,870,0),(502220,1636076465,870,0),(502221,1636076483,870,0),(502222,1636076465,870,0),(502223,1636076483,870,0),(502228,1636076486,870,0),(502250,1636076483,870,0),(502261,1636076463,870,0),(502267,1636076483,870,0),(502289,1636076463,870,0),(502290,1636076463,870,0),(502333,1636075913,870,0),(502343,1636075907,870,0),(502345,1636075907,870,0),(502347,1636075907,870,0),(502350,1636075907,870,0),(502376,1636075913,870,0),(502408,1636075913,870,0),(502411,1636075913,870,0),(502458,1636076691,870,0),(502464,1636076691,870,0),(502466,1636076691,870,0),(502472,1636076691,870,0),(502495,1636076691,870,0),(502496,1636076691,870,0),(502499,1636076691,870,0),(502502,1636076691,870,0),(502507,1636076691,870,0),(502521,1636076691,870,0),(502617,1636075907,870,0),(502618,1636075377,870,0),(502621,1636075907,870,0),(502628,1636075907,870,0),(502632,1636075907,870,0),(502649,1636075907,870,0),(502651,1636075907,870,0),(502656,1636075907,870,0),(502657,1636075907,870,0),(502661,1636075907,870,0),(502665,1636075907,870,0),(502710,1636076483,870,0),(502714,1636076483,870,0),(502750,1636076483,870,0),(502760,1636076483,870,0),(502769,1636076483,870,0),(502778,1636076483,870,0),(502864,1636076475,870,0),(502909,1636076475,870,0),(502913,1636076475,870,0),(502926,1636076475,870,0),(502929,1636076475,870,0),(502939,1636076475,870,0),(503028,1636076475,870,0),(503035,1636076475,870,0),(503040,1636076475,870,0),(503049,1636076475,870,0),(503119,1636076475,870,0),(503153,1636076475,870,0),(503264,1636076483,870,0),(503266,1636076483,870,0),(503267,1636076483,870,0),(503268,1636076614,870,0),(503270,1636076498,870,0),(503276,1636076505,870,0),(503279,1636076517,870,0),(503281,1636076539,870,0),(503283,1636076483,870,0),(503311,1636076626,870,0),(503314,1636076626,870,0),(503315,1636076626,870,0),(503317,1636076626,870,0),(503318,1636076626,870,0),(503321,1636076626,870,0),(503518,1636076691,870,0),(503531,1636076691,870,0),(503591,1636076691,870,0),(504023,1636076614,870,0),(504037,1636076614,870,0),(504188,1636076624,870,0),(504197,1636076614,870,0),(504200,1636076614,870,0),(504201,1636076614,870,0),(504207,1636076618,870,0),(504209,1636076624,870,0),(504216,1636076614,870,0),(504218,1636076624,870,0),(504235,1636076262,870,0),(504236,1636076295,870,0),(504238,1636076371,870,0),(504240,1636076264,870,0),(504253,1636076297,870,0),(504256,1636076272,870,0),(504265,1636076299,870,0),(504274,1636076282,870,0),(504344,1636076327,870,0),(504350,1636076334,870,0),(504351,1636076309,870,0),(504370,1636076402,870,0),(504372,1636076358,870,0),(504407,1636076298,870,0),(504408,1636076308,870,0),(504409,1636076308,870,0),(504410,1636076298,870,0),(504412,1636076342,870,0),(504413,1636076307,870,0),(504414,1636076307,870,0),(504415,1636076349,870,0),(504416,1636076316,870,0),(504417,1636076307,870,0),(504418,1636076317,870,0),(504420,1636076307,870,0),(504421,1636076342,870,0),(504422,1636076308,870,0),(504423,1636076298,870,0),(504424,1636076314,870,0),(504425,1636076314,870,0),(504426,1636076311,870,0),(504427,1636076311,870,0),(504429,1636076303,870,0),(504430,1636076308,870,0),(504432,1636076304,870,0),(504433,1636076304,870,0),(504434,1636076304,870,0),(504435,1636076336,870,0),(504436,1636076298,870,0),(504437,1636076299,870,0),(504438,1636076299,870,0),(504442,1636076321,870,0),(504443,1636076325,870,0),(504448,1636076307,870,0),(504454,1636076299,870,0),(504461,1636076336,870,0),(504466,1636076348,870,0),(504471,1636076465,870,0),(504472,1636076465,870,0),(504474,1636076465,870,0),(504477,1636076465,870,0),(504479,1636076465,870,0),(504480,1636076465,870,0),(504481,1636076465,870,0),(504482,1636076465,870,0),(504484,1636076465,870,0),(504489,1636076465,870,0),(504492,1636076465,870,0),(504496,1636076465,870,0),(504497,1636076465,870,0),(504502,1636076465,870,0),(504507,1636076605,870,0),(504513,1636076465,870,0),(504518,1636076475,870,0),(504519,1636076475,870,0),(504520,1636076475,870,0),(504521,1636076475,870,0),(504524,1636076465,870,0),(504528,1636076465,870,0),(504529,1636076465,870,0),(504530,1636076465,870,0),(504531,1636076465,870,0),(504563,1636076475,870,0),(504599,1636076475,870,0),(504617,1636076606,870,0),(504626,1636076475,870,0),(504627,1636076475,870,0),(504628,1636076475,870,0),(504636,1636076475,870,0),(504652,1636076475,870,0),(504677,1636076614,870,0),(504689,1636076614,870,0),(504730,1636076614,870,0),(504737,1636076614,870,0),(504738,1636076614,870,0),(504739,1636076614,870,0),(504740,1636076614,870,0),(504751,1636076614,870,0),(504755,1636076614,870,0),(504766,1636076614,870,0),(504769,1636076614,870,0),(504774,1636076614,870,0),(504824,1636076614,870,0),(504849,1636076530,870,0),(505135,1636076614,870,0),(505196,1636075377,870,0),(505324,1636075907,870,0),(505856,1636076430,870,0),(505879,1636076663,870,0),(505901,1636075377,870,0),(505907,1636075377,870,0),(505914,1636075377,870,0),(505917,1636075377,870,0),(505970,1636075907,870,0),(506011,1636075377,870,0),(506072,1636075377,870,0),(506130,1636075377,870,0),(506177,1636075377,870,0),(506215,1636076431,870,0),(506260,1636076423,870,0),(506303,1636076449,870,0),(506337,1636076411,870,0),(506354,1636076415,870,0),(506391,1636076444,870,0),(507670,1636076693,870,0),(507674,1636076693,870,0),(507678,1636076693,870,0),(507686,1636076693,870,0),(507701,1636076693,870,0),(509197,1636076693,870,0),(509203,1636076693,870,0),(509204,1636076693,870,0),(510545,1636078279,870,0),(517833,1636075966,870,0),(518106,1636075966,870,0),(518114,1636075966,870,0),(518127,1636075966,870,0),(518268,1636075966,870,0),(518290,1636075966,870,0),(518295,1636075966,870,0),(518299,1636075966,870,0),(518379,1636075966,870,0),(518402,1636075966,870,0),(523058,1635979508,870,0),(523092,1635979508,870,0),(523093,1635979508,870,0),(523094,1635979508,870,0),(523095,1635979508,870,0),(523174,1635979508,870,0),(523247,1635979508,870,0),(527909,1635979508,870,0),(527921,1635979508,870,0),(536277,1636076296,870,0),(536401,1636076460,870,0),(536402,1636076460,870,0),(536403,1636078040,870,0),(536413,1636076449,870,0),(536414,1636076450,870,0),(537000,1636076481,870,0),(537015,1636076414,870,0),(537116,1636079340,870,0),(537126,1636076620,870,0),(561780,1636075357,860,0),(561792,1636075402,860,0),(561824,1636075367,860,0),(561828,1636075387,860,0),(561831,1636075340,860,0),(561854,1636075315,860,0),(561988,1636075329,860,0),(562007,1636075318,860,0),(562042,1636075366,860,0),(563990,1635979626,1,0),(564001,1635979626,1,0),(564002,1635979626,1,0),(564003,1635979626,1,0),(564004,1635979626,1,0),(581334,1636076243,870,0),(582289,1635979401,1064,0),(582376,1635979401,1064,0),(582382,1635979401,1064,0),(582391,1635979401,1064,0);


--
-- Table structure for table `custom_solocraft_character_stats`
--

DROP TABLE IF EXISTS `custom_solocraft_character_stats`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!40101 SET character_set_client = utf8 */;
CREATE TABLE `custom_solocraft_character_stats` (
  `guid` int unsigned NOT NULL,
  `Difficulty` float NOT NULL,
  `GroupSize` int(11) NOT NULL,
  `SpellPower` int(10) unsigned NOT NULL DEFAULT '0',
  `Stats` float NOT NULL DEFAULT '100',
  PRIMARY KEY (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Dumping data for table `custom_solocraft_character_stats`
--

LOCK TABLES `custom_solocraft_character_stats` WRITE;
/*!40000 ALTER TABLE `custom_solocraft_character_stats` DISABLE KEYS */;
/*!40000 ALTER TABLE `custom_solocraft_character_stats` ENABLE KEYS */;
UNLOCK TABLES;


/*Table structure for table `custom_transmogrification` */

DROP TABLE IF EXISTS `custom_transmogrification`;

CREATE TABLE `custom_transmogrification` (
  `GUID` int(10) unsigned NOT NULL COMMENT 'Item guidLow',
  `FakeEntry` int(10) unsigned NOT NULL COMMENT 'Item entry',
  `Owner` int(10) unsigned NOT NULL COMMENT 'Player guidLow',
  PRIMARY KEY (`GUID`),
  KEY `Owner` (`Owner`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='don''t work just yet.';

/*Data for the table `custom_transmogrification` */

/*Table structure for table `custom_transmogrification_sets` */

DROP TABLE IF EXISTS `custom_transmogrification_sets`;

CREATE TABLE `custom_transmogrification_sets` (
  `Owner` int(10) unsigned NOT NULL COMMENT 'Player guidlow',
  `PresetID` tinyint(3) unsigned NOT NULL COMMENT 'Preset identifier',
  `SetName` text COMMENT 'SetName',
  `SetData` text COMMENT 'Slot1 Entry1 Slot2 Entry2',
  PRIMARY KEY (`Owner`,`PresetID`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='6_1';

/*Data for the table `custom_transmogrification_sets` */

/*Table structure for table `daily_players_reports` */

DROP TABLE IF EXISTS `daily_players_reports`;

CREATE TABLE `daily_players_reports` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0',
  `creation_time` int(10) unsigned NOT NULL DEFAULT '0',
  `average` float NOT NULL DEFAULT '0',
  `total_reports` bigint(20) unsigned NOT NULL DEFAULT '0',
  `speed_reports` bigint(20) unsigned NOT NULL DEFAULT '0',
  `fly_reports` bigint(20) unsigned NOT NULL DEFAULT '0',
  `jump_reports` bigint(20) unsigned NOT NULL DEFAULT '0',
  `waterwalk_reports` bigint(20) unsigned NOT NULL DEFAULT '0',
  `teleportplane_reports` bigint(20) unsigned NOT NULL DEFAULT '0',
  `climb_reports` bigint(20) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `daily_players_reports` */

/*Table structure for table `executed_services` */

DROP TABLE IF EXISTS `executed_services`;

CREATE TABLE `executed_services` (
  `id` int(11) unsigned NOT NULL AUTO_INCREMENT,
  `type` enum('rename','change_acc','customize','change_race','change_class','change_prof','char_restore','guild_rename','unban','level_down','marketplace','transfer','boost','item_restore','boost_profession','boost_profession_small') NOT NULL,
  `guid` int(11) unsigned NOT NULL DEFAULT '0' COMMENT '(player or guild)',
  `old_data` text NOT NULL,
  `new_data` text NOT NULL,
  `execute_date` text NOT NULL,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `executed_services` */

/*Table structure for table `fake_items` */

DROP TABLE IF EXISTS `fake_items`;

CREATE TABLE `fake_items` (
  `guid` int(11) NOT NULL,
  `fakeEntry` int(11) NOT NULL,
  PRIMARY KEY (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `fake_items` */

/*Table structure for table `game_event_condition_save` */

DROP TABLE IF EXISTS `game_event_condition_save`;

CREATE TABLE `game_event_condition_save` (
  `eventEntry` tinyint(3) unsigned NOT NULL,
  `condition_id` int(10) unsigned NOT NULL DEFAULT '0',
  `done` float DEFAULT '0',
  PRIMARY KEY (`eventEntry`,`condition_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `game_event_condition_save` */

/*Table structure for table `game_event_save` */

DROP TABLE IF EXISTS `game_event_save`;

CREATE TABLE `game_event_save` (
  `eventEntry` tinyint(3) unsigned NOT NULL,
  `state` tinyint(3) unsigned NOT NULL DEFAULT '1',
  `next_start` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`eventEntry`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `game_event_save` */

/*Table structure for table `gameobject_respawn` */

DROP TABLE IF EXISTS `gameobject_respawn`;

CREATE TABLE `gameobject_respawn` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier',
  `respawnTime` int(10) unsigned NOT NULL DEFAULT '0',
  `mapId` smallint(10) unsigned NOT NULL DEFAULT '0',
  `instanceId` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Instance Identifier',
  PRIMARY KEY (`guid`,`instanceId`),
  KEY `idx_instance` (`instanceId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Grid Loading System';

/*Data for the table `gameobject_respawn` */

insert  into `gameobject_respawn`(`guid`,`respawnTime`,`mapId`,`instanceId`) values (540609,1636074748,860,0);

/*Table structure for table `gm_subsurveys` */

DROP TABLE IF EXISTS `gm_subsurveys`;

CREATE TABLE `gm_subsurveys` (
  `surveyId` int(10) unsigned NOT NULL AUTO_INCREMENT,
  `subsurveyId` int(10) unsigned NOT NULL DEFAULT '0',
  `rank` int(10) unsigned NOT NULL DEFAULT '0',
  `comment` text NOT NULL,
  PRIMARY KEY (`surveyId`,`subsurveyId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Player System';

/*Data for the table `gm_subsurveys` */

/*Table structure for table `gm_surveys` */

DROP TABLE IF EXISTS `gm_surveys`;

CREATE TABLE `gm_surveys` (
  `surveyId` int(10) unsigned NOT NULL AUTO_INCREMENT,
  `guid` int(10) unsigned NOT NULL DEFAULT '0',
  `mainSurvey` int(10) unsigned NOT NULL DEFAULT '0',
  `overallComment` longtext NOT NULL,
  `createTime` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`surveyId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Player System';

/*Data for the table `gm_surveys` */

/*Table structure for table `gm_tickets` */

DROP TABLE IF EXISTS `gm_tickets`;

CREATE TABLE `gm_tickets` (
  `ticketId` int(10) unsigned NOT NULL AUTO_INCREMENT,
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier of ticket creator',
  `name` varchar(12) NOT NULL COMMENT 'Name of ticket creator',
  `message` text NOT NULL,
  `createTime` int(10) unsigned NOT NULL DEFAULT '0',
  `mapId` smallint(5) unsigned NOT NULL DEFAULT '0',
  `posX` float NOT NULL DEFAULT '0',
  `posY` float NOT NULL DEFAULT '0',
  `posZ` float NOT NULL DEFAULT '0',
  `lastModifiedTime` int(10) unsigned NOT NULL DEFAULT '0',
  `closedBy` int(10) NOT NULL DEFAULT '0',
  `assignedTo` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'GUID of admin to whom ticket is assigned',
  `comment` text NOT NULL,
  `response` text NOT NULL,
  `completed` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `escalated` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `viewed` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `haveTicket` tinyint(3) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`ticketId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Player System';

/*Data for the table `gm_tickets` */

/*Table structure for table `group_completed_challenges` */

DROP TABLE IF EXISTS `group_completed_challenges`;

CREATE TABLE `group_completed_challenges` (
  `map` int(10) unsigned NOT NULL,
  `attemptId` int(10) unsigned NOT NULL DEFAULT '0',
  `completion_time` int(10) unsigned NOT NULL DEFAULT '0',
  `completion_date` int(10) unsigned NOT NULL DEFAULT '0',
  `medal_earned` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `group_members` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `member_1_guid` int(10) unsigned NOT NULL DEFAULT '0',
  `member_1_spec` int(10) unsigned NOT NULL DEFAULT '0',
  `member_2_guid` int(10) unsigned NOT NULL DEFAULT '0',
  `member_2_spec` int(10) unsigned NOT NULL DEFAULT '0',
  `member_3_guid` int(10) unsigned NOT NULL DEFAULT '0',
  `member_3_spec` int(10) unsigned NOT NULL DEFAULT '0',
  `member_4_guid` int(10) unsigned NOT NULL DEFAULT '0',
  `member_4_spec` int(10) unsigned NOT NULL DEFAULT '0',
  `member_5_guid` int(10) unsigned NOT NULL DEFAULT '0',
  `member_5_spec` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`map`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `group_completed_challenges` */

/*Table structure for table `group_instance` */

DROP TABLE IF EXISTS `group_instance`;

CREATE TABLE `group_instance` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0',
  `instance` int(10) unsigned NOT NULL DEFAULT '0',
  `permanent` tinyint(3) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`,`instance`),
  KEY `instance` (`instance`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `group_instance` */

/*Table structure for table `group_member` */

DROP TABLE IF EXISTS `group_member`;

CREATE TABLE `group_member` (
  `guid` int(10) unsigned NOT NULL,
  `memberGuid` int(10) unsigned NOT NULL,
  `memberFlags` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `subgroup` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `roles` tinyint(3) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`,`memberGuid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Groups';

/*Data for the table `group_member` */

/*Table structure for table `groups` */

DROP TABLE IF EXISTS `groups`;

CREATE TABLE `groups` (
  `guid` int(10) unsigned NOT NULL,
  `leaderGuid` int(10) unsigned NOT NULL,
  `lootMethod` tinyint(3) unsigned NOT NULL,
  `looterGuid` int(10) unsigned NOT NULL,
  `lootThreshold` tinyint(3) unsigned NOT NULL,
  `icon1` int(10) unsigned NOT NULL,
  `icon2` int(10) unsigned NOT NULL,
  `icon3` int(10) unsigned NOT NULL,
  `icon4` int(10) unsigned NOT NULL,
  `icon5` int(10) unsigned NOT NULL,
  `icon6` int(10) unsigned NOT NULL,
  `icon7` int(10) unsigned NOT NULL,
  `icon8` int(10) unsigned NOT NULL,
  `groupType` tinyint(3) unsigned NOT NULL,
  `difficulty` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `raiddifficulty` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `slot` tinyint(3) unsigned NOT NULL,
  PRIMARY KEY (`guid`),
  KEY `leaderGuid` (`leaderGuid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Groups';

/*Data for the table `groups` */

/*Table structure for table `guild` */

DROP TABLE IF EXISTS `guild`;

CREATE TABLE `guild` (
  `guildid` int(10) unsigned NOT NULL DEFAULT '0',
  `name` varchar(24) NOT NULL DEFAULT '',
  `leaderguid` int(10) unsigned NOT NULL DEFAULT '0',
  `EmblemStyle` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `EmblemColor` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `BorderStyle` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `BorderColor` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `BackgroundColor` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `info` text NOT NULL,
  `motd` varchar(128) NOT NULL DEFAULT '',
  `createdate` int(10) unsigned NOT NULL DEFAULT '0',
  `BankMoney` bigint(20) unsigned NOT NULL DEFAULT '0',
  `level` int(10) unsigned DEFAULT '1',
  `experience` bigint(20) unsigned DEFAULT '0',
  PRIMARY KEY (`guildid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Guild System';

/*Data for the table `guild` */

/*Table structure for table `guild_achievement` */

DROP TABLE IF EXISTS `guild_achievement`;

CREATE TABLE `guild_achievement` (
  `guildId` int(10) unsigned NOT NULL,
  `achievement` smallint(5) unsigned NOT NULL,
  `date` int(10) unsigned NOT NULL DEFAULT '0',
  `guids` text NOT NULL,
  PRIMARY KEY (`guildId`,`achievement`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `guild_achievement` */

/*Table structure for table `guild_achievement_progress` */

DROP TABLE IF EXISTS `guild_achievement_progress`;

CREATE TABLE `guild_achievement_progress` (
  `guildId` int(10) unsigned NOT NULL,
  `criteria` smallint(5) unsigned NOT NULL,
  `counter` bigint(20) unsigned NOT NULL,
  `date` int(10) unsigned NOT NULL DEFAULT '0',
  `completedGuid` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guildId`,`criteria`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `guild_achievement_progress` */

/*Table structure for table `guild_bank_eventlog` */

DROP TABLE IF EXISTS `guild_bank_eventlog`;

CREATE TABLE `guild_bank_eventlog` (
  `guildid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Guild Identificator',
  `LogGuid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Log record identificator - auxiliary column',
  `TabId` tinyint(3) unsigned NOT NULL DEFAULT '0' COMMENT 'Guild bank TabId',
  `EventType` tinyint(3) unsigned NOT NULL DEFAULT '0' COMMENT 'Event type',
  `PlayerGuid` int(10) unsigned NOT NULL DEFAULT '0',
  `ItemOrMoney` int(10) unsigned NOT NULL DEFAULT '0',
  `ItemStackCount` smallint(5) unsigned NOT NULL DEFAULT '0',
  `DestTabId` tinyint(3) unsigned NOT NULL DEFAULT '0' COMMENT 'Destination Tab Id',
  `TimeStamp` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Event UNIX time',
  PRIMARY KEY (`guildid`,`LogGuid`,`TabId`),
  KEY `guildid_key` (`guildid`),
  KEY `Idx_PlayerGuid` (`PlayerGuid`),
  KEY `Idx_LogGuid` (`LogGuid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `guild_bank_eventlog` */

/*Table structure for table `guild_bank_item` */

DROP TABLE IF EXISTS `guild_bank_item`;

CREATE TABLE `guild_bank_item` (
  `guildid` int(10) unsigned NOT NULL DEFAULT '0',
  `TabId` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `SlotId` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `item_guid` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guildid`,`TabId`,`SlotId`),
  KEY `guildid_key` (`guildid`),
  KEY `Idx_item_guid` (`item_guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `guild_bank_item` */

/*Table structure for table `guild_bank_right` */

DROP TABLE IF EXISTS `guild_bank_right`;

CREATE TABLE `guild_bank_right` (
  `guildid` int(10) unsigned NOT NULL DEFAULT '0',
  `TabId` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `rid` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `gbright` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `SlotPerDay` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guildid`,`TabId`,`rid`),
  KEY `guildid_key` (`guildid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `guild_bank_right` */

/*Table structure for table `guild_bank_tab` */

DROP TABLE IF EXISTS `guild_bank_tab`;

CREATE TABLE `guild_bank_tab` (
  `guildid` int(10) unsigned NOT NULL DEFAULT '0',
  `TabId` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `TabName` varchar(16) NOT NULL DEFAULT '',
  `TabIcon` varchar(100) NOT NULL DEFAULT '',
  `TabText` varchar(500) DEFAULT NULL,
  PRIMARY KEY (`guildid`,`TabId`),
  KEY `guildid_key` (`guildid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `guild_bank_tab` */

/*Table structure for table `guild_challenges` */

DROP TABLE IF EXISTS `guild_challenges`;

CREATE TABLE `guild_challenges` (
  `guild_id` int(11) unsigned NOT NULL,
  `dungeon` smallint(3) unsigned NOT NULL DEFAULT '0',
  `raid` smallint(3) unsigned NOT NULL DEFAULT '0',
  `rated_bg` smallint(3) unsigned NOT NULL DEFAULT '0',
  `scenario` smallint(3) unsigned NOT NULL DEFAULT '0',
  `dungeon_challenge` smallint(3) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guild_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `guild_challenges` */

/*Table structure for table `guild_completed_challenges` */

DROP TABLE IF EXISTS `guild_completed_challenges`;

CREATE TABLE `guild_completed_challenges` (
  `map` int(10) unsigned NOT NULL,
  `guildId` int(10) unsigned NOT NULL,
  `attemptId` int(10) unsigned NOT NULL DEFAULT '0',
  `completion_time` int(10) unsigned NOT NULL DEFAULT '0',
  `completion_date` int(10) unsigned NOT NULL DEFAULT '0',
  `medal_earned` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `guild_members` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `member_1_guid` int(10) unsigned NOT NULL DEFAULT '0',
  `member_1_spec` int(10) unsigned NOT NULL DEFAULT '0',
  `member_2_guid` int(10) unsigned NOT NULL DEFAULT '0',
  `member_2_spec` int(10) unsigned NOT NULL DEFAULT '0',
  `member_3_guid` int(10) unsigned NOT NULL DEFAULT '0',
  `member_3_spec` int(10) unsigned NOT NULL DEFAULT '0',
  `member_4_guid` int(10) unsigned NOT NULL DEFAULT '0',
  `member_4_spec` int(10) unsigned NOT NULL DEFAULT '0',
  `member_5_guid` int(10) unsigned NOT NULL DEFAULT '0',
  `member_5_spec` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`map`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `guild_completed_challenges` */

/*Table structure for table `guild_eventlog` */

DROP TABLE IF EXISTS `guild_eventlog`;

CREATE TABLE `guild_eventlog` (
  `guildid` int(10) unsigned NOT NULL COMMENT 'Guild Identificator',
  `LogGuid` int(10) unsigned NOT NULL COMMENT 'Log record identificator - auxiliary column',
  `EventType` tinyint(3) unsigned NOT NULL COMMENT 'Event type',
  `PlayerGuid1` int(10) unsigned NOT NULL COMMENT 'Player 1',
  `PlayerGuid2` int(10) unsigned NOT NULL COMMENT 'Player 2',
  `NewRank` tinyint(3) unsigned NOT NULL COMMENT 'New rank(in case promotion/demotion)',
  `TimeStamp` int(10) unsigned NOT NULL COMMENT 'Event UNIX time',
  PRIMARY KEY (`guildid`,`LogGuid`),
  KEY `Idx_PlayerGuid1` (`PlayerGuid1`),
  KEY `Idx_PlayerGuid2` (`PlayerGuid2`),
  KEY `Idx_LogGuid` (`LogGuid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Guild Eventlog';

/*Data for the table `guild_eventlog` */

/*Table structure for table `guild_finder_applicant` */

DROP TABLE IF EXISTS `guild_finder_applicant`;

CREATE TABLE `guild_finder_applicant` (
  `guildId` int(10) unsigned DEFAULT NULL,
  `playerGuid` int(10) unsigned DEFAULT NULL,
  `availability` tinyint(3) unsigned DEFAULT '0',
  `classRole` tinyint(3) unsigned DEFAULT '0',
  `interests` tinyint(3) unsigned DEFAULT '0',
  `comment` varchar(255) DEFAULT NULL,
  `submitTime` int(10) unsigned DEFAULT NULL,
  UNIQUE KEY `guildId` (`guildId`,`playerGuid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `guild_finder_applicant` */

/*Table structure for table `guild_finder_guild_settings` */

DROP TABLE IF EXISTS `guild_finder_guild_settings`;

CREATE TABLE `guild_finder_guild_settings` (
  `guildId` int(10) unsigned NOT NULL,
  `availability` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `classRoles` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `interests` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `level` tinyint(3) unsigned NOT NULL DEFAULT '1',
  `listed` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `comment` varchar(255) DEFAULT NULL,
  PRIMARY KEY (`guildId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `guild_finder_guild_settings` */

/*Table structure for table `guild_member` */

DROP TABLE IF EXISTS `guild_member`;

CREATE TABLE `guild_member` (
  `guildid` int(10) unsigned NOT NULL COMMENT 'Guild Identificator',
  `guid` int(10) unsigned NOT NULL,
  `rank` tinyint(3) unsigned NOT NULL,
  `pnote` varchar(31) NOT NULL DEFAULT '',
  `offnote` varchar(31) NOT NULL DEFAULT '',
  `achievement_points` smallint(5) unsigned NOT NULL DEFAULT '0',
  `first_prof_skill` smallint(5) unsigned NOT NULL DEFAULT '0',
  `first_prof_value` smallint(5) unsigned NOT NULL DEFAULT '0',
  `first_prof_rank` smallint(5) unsigned NOT NULL DEFAULT '0',
  `first_prof_recipes` text,
  `second_prof_skill` smallint(5) unsigned NOT NULL DEFAULT '0',
  `second_prof_value` smallint(5) unsigned NOT NULL DEFAULT '0',
  `second_prof_rank` smallint(5) unsigned NOT NULL DEFAULT '0',
  `second_prof_recipes` text,
  UNIQUE KEY `guid_key` (`guid`),
  KEY `guildid_key` (`guildid`),
  KEY `guildid_rank_key` (`guildid`,`rank`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Guild System';

/*Data for the table `guild_member` */

/*Table structure for table `guild_member_withdraw` */

DROP TABLE IF EXISTS `guild_member_withdraw`;

CREATE TABLE `guild_member_withdraw` (
  `guid` int(10) unsigned NOT NULL,
  `tab0` int(10) unsigned NOT NULL DEFAULT '0',
  `tab1` int(10) unsigned NOT NULL DEFAULT '0',
  `tab2` int(10) unsigned NOT NULL DEFAULT '0',
  `tab3` int(10) unsigned NOT NULL DEFAULT '0',
  `tab4` int(10) unsigned NOT NULL DEFAULT '0',
  `tab5` int(10) unsigned NOT NULL DEFAULT '0',
  `tab6` int(10) unsigned NOT NULL DEFAULT '0',
  `tab7` int(10) unsigned NOT NULL DEFAULT '0',
  `money` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Guild Member Daily Withdraws';

/*Data for the table `guild_member_withdraw` */

/*Table structure for table `guild_newslog` */

DROP TABLE IF EXISTS `guild_newslog`;

CREATE TABLE `guild_newslog` (
  `guildid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Guild Identificator',
  `LogGuid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Log record identificator - auxiliary column',
  `EventType` tinyint(3) unsigned NOT NULL DEFAULT '0' COMMENT 'Event type',
  `PlayerGuid` int(10) unsigned NOT NULL DEFAULT '0',
  `Flags` int(10) unsigned NOT NULL DEFAULT '0',
  `Value` int(10) unsigned NOT NULL DEFAULT '0',
  `TimeStamp` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Event UNIX time',
  PRIMARY KEY (`guildid`,`LogGuid`),
  KEY `guildid_key` (`guildid`),
  KEY `Idx_PlayerGuid` (`PlayerGuid`),
  KEY `Idx_LogGuid` (`LogGuid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `guild_newslog` */

/*Table structure for table `guild_rank` */

DROP TABLE IF EXISTS `guild_rank`;

CREATE TABLE `guild_rank` (
  `guildid` int(10) unsigned NOT NULL DEFAULT '0',
  `rindex` tinyint(3) unsigned NOT NULL,
  `rid` tinyint(3) unsigned NOT NULL,
  `rname` varchar(20) NOT NULL DEFAULT '',
  `rights` mediumint(8) unsigned NOT NULL DEFAULT '0',
  `BankMoneyPerDay` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guildid`,`rid`),
  KEY `Idx_rid` (`rid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Guild System';

/*Data for the table `guild_rank` */

/*Table structure for table `guild_reputation` */

DROP TABLE IF EXISTS `guild_reputation`;

CREATE TABLE `guild_reputation` (
  `guid` int(10) unsigned NOT NULL,
  `guild` int(10) unsigned NOT NULL,
  `reputation` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `guild_reputation` */

/*Table structure for table `instance` */

DROP TABLE IF EXISTS `instance`;

CREATE TABLE `instance` (
  `id` int(10) unsigned NOT NULL DEFAULT '0',
  `map` smallint(5) unsigned NOT NULL DEFAULT '0',
  `resettime` int(10) unsigned NOT NULL DEFAULT '0',
  `difficulty` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `lfg` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `completedEncounters` int(10) unsigned NOT NULL DEFAULT '0',
  `data` tinytext NOT NULL,
  PRIMARY KEY (`id`),
  KEY `map` (`map`),
  KEY `resettime` (`resettime`),
  KEY `difficulty` (`difficulty`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `instance` */

/*Table structure for table `instance_reset` */

DROP TABLE IF EXISTS `instance_reset`;

CREATE TABLE `instance_reset` (
  `mapid` smallint(5) unsigned NOT NULL DEFAULT '0',
  `difficulty` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `resettime` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`mapid`,`difficulty`),
  KEY `difficulty` (`difficulty`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `instance_reset` */

insert  into `instance_reset`(`mapid`,`difficulty`,`resettime`) values (33,2,1636189200),(36,2,1636189200),(249,3,1636534800),(249,4,1636534800),(269,2,1636189200),(409,9,1636534800),(469,9,1636534800),(509,3,1636189200),(531,9,1636534800),(532,3,1636534800),(533,3,1636534800),(533,4,1636534800),(534,4,1636534800),(540,2,1636189200),(542,2,1636189200),(543,2,1636189200),(544,4,1636534800),(545,2,1636189200),(546,2,1636189200),(547,2,1636189200),(548,4,1636534800),(550,4,1636534800),(552,2,1636189200),(553,2,1636189200),(554,2,1636189200),(555,2,1636189200),(556,2,1636189200),(557,2,1636189200),(558,2,1636189200),(560,2,1636189200),(564,4,1636534800),(565,4,1636534800),(568,2,1636189200),(574,2,1636189200),(575,2,1636189200),(576,2,1636189200),(578,2,1636189200),(580,4,1636534800),(585,2,1636189200),(595,2,1636189200),(598,2,1636189200),(599,2,1636189200),(600,2,1636189200),(601,2,1636189200),(602,2,1636189200),(603,3,1636534800),(603,4,1636534800),(604,2,1636189200),(608,2,1636189200),(615,3,1636534800),(615,4,1636534800),(616,3,1636534800),(616,4,1636534800),(619,2,1636189200),(624,3,1636534800),(624,4,1636534800),(631,3,1636534800),(631,4,1636534800),(631,5,1636534800),(631,6,1636534800),(632,2,1636189200),(643,2,1636189200),(644,2,1636189200),(645,2,1636189200),(649,3,1636534800),(649,4,1636534800),(649,5,1636534800),(649,6,1636534800),(650,2,1636189200),(657,2,1636189200),(658,2,1636189200),(668,2,1636189200),(669,3,1636534800),(669,4,1636534800),(669,5,1636534800),(669,6,1636534800),(670,2,1636189200),(671,3,1636534800),(671,4,1636534800),(671,5,1636534800),(671,6,1636534800),(720,3,1636534800),(720,4,1636534800),(720,5,1636534800),(720,6,1636534800),(724,3,1636534800),(724,4,1636534800),(724,5,1636534800),(724,6,1636534800),(725,2,1636189200),(754,3,1636534800),(754,4,1636534800),(754,5,1636534800),(754,6,1636534800),(755,2,1636189200),(757,3,1636534800),(757,4,1636534800),(757,5,1636534800),(757,6,1636534800),(859,2,1636189200),(938,2,1636189200),(939,2,1636189200),(940,2,1636189200),(959,2,1636189200),(960,2,1636189200),(961,2,1636189200),(962,2,1636189200),(967,3,1636534800),(967,4,1636534800),(967,5,1636534800),(967,6,1636534800),(994,2,1636189200),(996,3,1636534800),(996,4,1636534800),(996,5,1636534800),(996,6,1636534800),(1001,2,1636189200),(1004,2,1636189200),(1007,2,1636189200),(1008,3,1636534800),(1008,4,1636534800),(1008,5,1636534800),(1008,6,1636534800),(1009,3,1636534800),(1009,4,1636534800),(1009,5,1636534800),(1009,6,1636534800),(1011,2,1636189200),(1098,3,1636534800),(1098,4,1636534800),(1098,5,1636534800),(1098,6,1636534800),(1136,3,1636534800),(1136,4,1636534800),(1136,5,1636534800),(1136,6,1636534800);

/*Table structure for table `item_deleted` */

DROP TABLE IF EXISTS `item_deleted`;

CREATE TABLE `item_deleted` (
  `id` int(11) NOT NULL AUTO_INCREMENT,
  `owner_guid` int(11) NOT NULL,
  `old_item_guid` int(11) NOT NULL,
  `item_entry` int(11) NOT NULL,
  `item_count` int(11) NOT NULL,
  `delete_date` int(11) NOT NULL,
  `delete_type` int(11) NOT NULL,
  `restored` tinyint(1) NOT NULL DEFAULT '0',
  `restore_date` int(11) NOT NULL DEFAULT '0',
  PRIMARY KEY (`id`),
  KEY `owner_guid_old_item_guid` (`owner_guid`,`old_item_guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `item_deleted` */

/*Table structure for table `item_instance` */

DROP TABLE IF EXISTS `item_instance`;

CREATE TABLE `item_instance` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0',
  `itemEntry` mediumint(8) unsigned NOT NULL DEFAULT '0',
  `owner_guid` int(10) unsigned NOT NULL DEFAULT '0',
  `creatorGuid` int(10) unsigned NOT NULL DEFAULT '0',
  `giftCreatorGuid` int(10) unsigned NOT NULL DEFAULT '0',
  `count` int(10) unsigned NOT NULL DEFAULT '1',
  `duration` int(10) NOT NULL DEFAULT '0',
  `charges` tinytext,
  `flags` mediumint(8) unsigned NOT NULL DEFAULT '0',
  `enchantments` text NOT NULL,
  `randomPropertyId` smallint(5) NOT NULL DEFAULT '0',
  `reforgeID` int(10) NOT NULL DEFAULT '0',
  `transmogrifyId` int(10) NOT NULL DEFAULT '0',
  `upgradeID` int(10) NOT NULL DEFAULT '0',
  `durability` smallint(5) unsigned NOT NULL DEFAULT '0',
  `playedTime` int(10) unsigned NOT NULL DEFAULT '0',
  `text` text,
  `pet_species` int(11) unsigned NOT NULL,
  `pet_breed` int(11) unsigned NOT NULL,
  `pet_quality` int(11) unsigned NOT NULL,
  `pet_level` int(11) unsigned NOT NULL,
  PRIMARY KEY (`guid`),
  KEY `idx_owner_guid` (`owner_guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Item System';

/*Data for the table `item_instance` */


/*Table structure for table `item_loot_items` */

DROP TABLE IF EXISTS `item_loot_items`;

CREATE TABLE `item_loot_items` (
  `container_id` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'guid of container (item_instance.guid)',
  `item_id` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'loot item entry (item_instance.itemEntry)',
  `item_count` int(10) NOT NULL DEFAULT '0' COMMENT 'stack size',
  `follow_rules` tinyint(1) NOT NULL DEFAULT '0' COMMENT 'follow loot rules',
  `ffa` tinyint(1) NOT NULL DEFAULT '0' COMMENT 'free-for-all',
  `blocked` tinyint(1) NOT NULL DEFAULT '0',
  `counted` tinyint(1) NOT NULL DEFAULT '0',
  `under_threshold` tinyint(1) NOT NULL DEFAULT '0',
  `needs_quest` tinyint(1) NOT NULL DEFAULT '0' COMMENT 'quest drop',
  `rnd_prop` int(10) NOT NULL DEFAULT '0' COMMENT 'random enchantment added when originally rolled',
  `rnd_suffix` int(10) NOT NULL DEFAULT '0' COMMENT 'random suffix added when originally rolled'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `item_loot_items` */

/*Table structure for table `item_loot_money` */

DROP TABLE IF EXISTS `item_loot_money`;

CREATE TABLE `item_loot_money` (
  `container_id` int(10) NOT NULL DEFAULT '0' COMMENT 'guid of container (item_instance.guid)',
  `money` int(10) NOT NULL DEFAULT '0' COMMENT 'money loot (in copper)'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `item_loot_money` */

/*Table structure for table `item_refund_instance` */

DROP TABLE IF EXISTS `item_refund_instance`;

CREATE TABLE `item_refund_instance` (
  `item_guid` int(10) unsigned NOT NULL COMMENT 'Item GUID',
  `player_guid` int(10) unsigned NOT NULL COMMENT 'Player GUID',
  `paidMoney` int(10) unsigned NOT NULL DEFAULT '0',
  `paidExtendedCost` smallint(5) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`item_guid`,`player_guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Item Refund System';

/*Data for the table `item_refund_instance` */

/*Table structure for table `item_soulbound_trade_data` */

DROP TABLE IF EXISTS `item_soulbound_trade_data`;

CREATE TABLE `item_soulbound_trade_data` (
  `itemGuid` int(10) unsigned NOT NULL COMMENT 'Item GUID',
  `allowedPlayers` text NOT NULL COMMENT 'Space separated GUID list of players who can receive this item in trade',
  PRIMARY KEY (`itemGuid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Item Refund System';

/*Data for the table `item_soulbound_trade_data` */

/*Table structure for table `lag_reports` */

DROP TABLE IF EXISTS `lag_reports`;

CREATE TABLE `lag_reports` (
  `reportId` int(10) unsigned NOT NULL AUTO_INCREMENT,
  `guid` int(10) unsigned NOT NULL DEFAULT '0',
  `lagType` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `mapId` smallint(5) unsigned NOT NULL DEFAULT '0',
  `posX` float NOT NULL DEFAULT '0',
  `posY` float NOT NULL DEFAULT '0',
  `posZ` float NOT NULL DEFAULT '0',
  `latency` int(10) unsigned NOT NULL DEFAULT '0',
  `createTime` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`reportId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Player System';

/*Data for the table `lag_reports` */

/*Table structure for table `lfg_data` */

DROP TABLE IF EXISTS `lfg_data`;

CREATE TABLE `lfg_data` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier',
  `dungeon` int(10) unsigned NOT NULL DEFAULT '0',
  `state` tinyint(3) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='LFG Data';

/*Data for the table `lfg_data` */

/*Table structure for table `mail` */

DROP TABLE IF EXISTS `mail`;

CREATE TABLE `mail` (
  `id` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Identifier',
  `messageType` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `stationery` tinyint(3) NOT NULL DEFAULT '41',
  `mailTemplateId` smallint(5) unsigned NOT NULL DEFAULT '0',
  `sender` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Character Global Unique Identifier',
  `receiver` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Character Global Unique Identifier',
  `subject` longtext,
  `body` longtext,
  `has_items` tinyint(3) unsigned NOT NULL DEFAULT '0',
  `expire_time` int(10) unsigned NOT NULL DEFAULT '0',
  `deliver_time` int(10) unsigned NOT NULL DEFAULT '0',
  `money` bigint(20) unsigned NOT NULL DEFAULT '0',
  `cod` bigint(20) unsigned NOT NULL DEFAULT '0',
  `checked` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`id`),
  KEY `idx_receiver` (`receiver`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Mail System';

/*Data for the table `mail` */


/*Table structure for table `mail_items` */

DROP TABLE IF EXISTS `mail_items`;

CREATE TABLE `mail_items` (
  `mail_id` int(10) unsigned NOT NULL DEFAULT '0',
  `item_guid` int(10) unsigned NOT NULL DEFAULT '0',
  `receiver` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Character Global Unique Identifier',
  PRIMARY KEY (`item_guid`),
  KEY `idx_receiver` (`receiver`),
  KEY `idx_mail_id` (`mail_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 ROW_FORMAT=DYNAMIC;

/*Data for the table `mail_items` */


/*Table structure for table `pet_aura` */

DROP TABLE IF EXISTS `pet_aura`;

CREATE TABLE `pet_aura` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0',
  `slot` tinyint(3) unsigned NOT NULL,
  `caster_guid` bigint(20) unsigned NOT NULL DEFAULT '0',
  `item_guid` bigint(20) unsigned NOT NULL DEFAULT '0',
  `spell` mediumint(8) unsigned NOT NULL DEFAULT '0',
  `effect_mask` int(10) unsigned NOT NULL DEFAULT '0',
  `recalculate_mask` int(10) unsigned DEFAULT '0',
  `stackcount` tinyint(3) unsigned NOT NULL DEFAULT '1',
  `maxduration` int(11) NOT NULL DEFAULT '0',
  `remaintime` int(11) NOT NULL DEFAULT '0',
  `remaincharges` tinyint(3) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`,`caster_guid`,`item_guid`,`spell`,`effect_mask`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `pet_aura` */

/*Table structure for table `pet_aura_effect` */

DROP TABLE IF EXISTS `pet_aura_effect`;

CREATE TABLE `pet_aura_effect` (
  `guid` int(10) unsigned NOT NULL,
  `slot` tinyint(3) unsigned NOT NULL,
  `effect` tinyint(3) unsigned NOT NULL,
  `base_amount` int(10) NOT NULL DEFAULT '0',
  `amount` int(10) NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`,`slot`,`effect`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `pet_aura_effect` */

/*Table structure for table `pet_spell` */

DROP TABLE IF EXISTS `pet_spell`;

CREATE TABLE `pet_spell` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier',
  `spell` mediumint(8) unsigned NOT NULL DEFAULT '0' COMMENT 'Spell Identifier',
  `active` tinyint(3) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`,`spell`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Pet System';

/*Data for the table `pet_spell` */


/*Table structure for table `pet_spell_cooldown` */

DROP TABLE IF EXISTS `pet_spell_cooldown`;

CREATE TABLE `pet_spell_cooldown` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'Global Unique Identifier, Low part',
  `spell` mediumint(8) unsigned NOT NULL DEFAULT '0' COMMENT 'Spell Identifier',
  `time` bigint(20) unsigned NOT NULL DEFAULT '0',
  `category_end` bigint(20) unsigned DEFAULT '0',
  PRIMARY KEY (`guid`,`spell`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `pet_spell_cooldown` */

/*Table structure for table `petition` */

DROP TABLE IF EXISTS `petition`;

CREATE TABLE `petition` (
  `ownerguid` int(10) unsigned NOT NULL,
  `petitionguid` int(10) unsigned DEFAULT '0',
  `name` varchar(24) NOT NULL,
  `type` tinyint(3) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`ownerguid`,`type`),
  UNIQUE KEY `index_ownerguid_petitionguid` (`ownerguid`,`petitionguid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Guild System';

/*Data for the table `petition` */

/*Table structure for table `petition_sign` */

DROP TABLE IF EXISTS `petition_sign`;

CREATE TABLE `petition_sign` (
  `ownerguid` int(10) unsigned NOT NULL,
  `petitionguid` int(10) unsigned NOT NULL DEFAULT '0',
  `playerguid` int(10) unsigned NOT NULL DEFAULT '0',
  `player_account` int(10) unsigned NOT NULL DEFAULT '0',
  `type` tinyint(3) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`petitionguid`,`playerguid`),
  KEY `Idx_playerguid` (`playerguid`),
  KEY `Idx_ownerguid` (`ownerguid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Guild System';

/*Data for the table `petition_sign` */

/*Table structure for table `players_reports_status` */

DROP TABLE IF EXISTS `players_reports_status`;

CREATE TABLE `players_reports_status` (
  `guid` int(10) unsigned NOT NULL DEFAULT '0',
  `creation_time` int(10) unsigned NOT NULL DEFAULT '0',
  `average` float NOT NULL DEFAULT '0',
  `total_reports` bigint(20) unsigned NOT NULL DEFAULT '0',
  `speed_reports` bigint(20) unsigned NOT NULL DEFAULT '0',
  `fly_reports` bigint(20) unsigned NOT NULL DEFAULT '0',
  `jump_reports` bigint(20) unsigned NOT NULL DEFAULT '0',
  `waterwalk_reports` bigint(20) unsigned NOT NULL DEFAULT '0',
  `teleportplane_reports` bigint(20) unsigned NOT NULL DEFAULT '0',
  `climb_reports` bigint(20) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `players_reports_status` */

/*Table structure for table `pool_quest_save` */

DROP TABLE IF EXISTS `pool_quest_save`;
CREATE TABLE `pool_quest_save`  (
  `pool_id` int UNSIGNED NOT NULL DEFAULT 0,
  `quest_id` int UNSIGNED NOT NULL DEFAULT 0,
  PRIMARY KEY (`pool_id`, `quest_id`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4;

-- ----------------------------
-- Records of pool_quest_save
-- ----------------------------
INSERT INTO `pool_quest_save` VALUES 
(334, 30473),
(348, 24629),
(349, 14104),
(350, 13905),
(351, 13916),
(352, 11377),
(353, 11669),
(354, 13423),
(356, 11363),
(357, 11385),
(358, 14080),
(359, 14076),
(360, 14136),
(361, 14092),
(362, 12759),
(363, 14107),
(380, 12736),
(381, 12741),
(382, 12762),
(384, 13192),
(385, 13154),
(386, 12587),
(500, 13674),
(501, 13763),
(502, 13770),
(503, 13774),
(504, 13780),
(505, 13785),
(506, 13666),
(507, 13616),
(508, 13741),
(509, 13747),
(510, 13758),
(511, 13753),
(512, 13107),
(513, 13112),
(514, 13832),
(515, 12961),
(516, 24579),
(523, 14080),
(524, 14112),
(525, 14136),
(526, 14092),
(527, 14108),
(528, 26536),
(529, 29360),
(530, 29365),
(531, 29352),
(532, 29314),
(533, 29322),
(534, 29345),
(535, 29342),
(536, 29359),
(537, 30658),
(537, 30700),
(537, 30701),
(538, 31526),
(539, 32001),
(540, 26227),
(541, 26183),
(542, 26557),
(543, 25161),
(544, 25105),
(600, 31703),
(601, 30156),
(602, 31706),
(603, 31720),
(605, 31109),
(605, 31487),
(605, 31494),
(605, 31496),
(605, 31502),
(605, 31503),
(605, 31504),
(608, 31808),
(5662, 13675),
(5663, 13762),
(5664, 13769),
(5665, 13773),
(5666, 13778),
(5667, 13784),
(5668, 13670),
(5669, 13603),
(5670, 13741),
(5671, 13746),
(5672, 13759),
(5673, 13752),
(5674, 13107),
(5675, 13114),
(5676, 13832),
(5677, 12961),
(5678, 24581),
(30136, 32215),
(30136, 32217),
(30136, 32227),
(30136, 32729),
(30137, 32538),
(30137, 32540),
(30137, 32544),
(30137, 32733),
(30138, 32204),
(30138, 32254),
(30138, 32299),
(30139, 32537),
(30139, 32546),
(30139, 32606),
(30140, 32219),
(30140, 32224),
(30140, 32225),
(30140, 32728),
(30141, 32525),
(30141, 32528),
(30141, 32531),
(30141, 32731),
(30142, 32293),
(30143, 32576),
(30145, 32301),
(30145, 32485),
(30145, 32627),
(30145, 32628),
(30145, 32633),
(30145, 32637),
(30146, 32265),
(30146, 32268),
(30146, 32288),
(30146, 32300),
(30146, 32302),
(30146, 32305),
(30147, 32572),
(30147, 32574),
(30148, 32228),
(30148, 32506),
(30149, 32551),
(30149, 32552),
(30149, 32554),
(30150, 32283),
(30150, 32297),
(30150, 32298),
(30151, 32556),
(30151, 32558),
(30151, 32559),
(30152, 32206),
(30152, 32493),
(30152, 32494),
(30153, 32209),
(30154, 32588),
(30155, 32677),
(30156, 32608);

/*Table structure for table `rated_pvp_info` */

DROP TABLE IF EXISTS `rated_pvp_info`;

CREATE TABLE `rated_pvp_info` (
  `guid` int(10) unsigned NOT NULL,
  `slot` tinyint(3) unsigned NOT NULL,
  `season` smallint(5) unsigned NOT NULL,
  `rank` smallint(5) unsigned DEFAULT '0',
  `rating` smallint(5) unsigned DEFAULT '0',
  `matchmaker_rating` smallint(5) unsigned DEFAULT '0',
  `week_best` smallint(5) unsigned DEFAULT '0',
  `week_games` smallint(5) unsigned DEFAULT '0',
  `week_wins` smallint(5) unsigned DEFAULT '0',
  `season_best` smallint(5) unsigned DEFAULT '0',
  `season_games` smallint(5) unsigned DEFAULT '0',
  `season_wins` smallint(5) unsigned DEFAULT '0',
  `last_week_best` smallint(5) unsigned DEFAULT '0',
  `bonus_reward` tinyint(1) NOT NULL DEFAULT '0',
  `win_streak` int(10) unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`guid`,`slot`,`season`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `rated_pvp_info` */

/*Table structure for table `reserved_name` */

DROP TABLE IF EXISTS `reserved_name`;

CREATE TABLE `reserved_name` (
  `name` varchar(12) NOT NULL DEFAULT '',
  PRIMARY KEY (`name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Player Reserved Names';

/*Data for the table `reserved_name` */

/*Table structure for table `ticket_bug` */

DROP TABLE IF EXISTS `ticket_bug`;

CREATE TABLE `ticket_bug` (
  `ticketId` int(10) unsigned NOT NULL,
  `playerGuid` bigint(20) unsigned NOT NULL,
  `bugNote` text NOT NULL,
  `ticketCreateTime` int(10) unsigned NOT NULL DEFAULT '0',
  `mapId` smallint(5) unsigned NOT NULL DEFAULT '0',
  `posX` float NOT NULL DEFAULT '0',
  `posY` float NOT NULL DEFAULT '0',
  `posZ` float NOT NULL DEFAULT '0',
  `orientation` float NOT NULL DEFAULT '0',
  `closedBy` bigint(20) NOT NULL DEFAULT '0',
  `assignedTo` bigint(20) unsigned NOT NULL DEFAULT '0' COMMENT 'GUID of admin to whom ticket is assigned',
  `comment` text NOT NULL,
  PRIMARY KEY (`ticketId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `ticket_bug` */

--
-- Table structure for table `updates`
--

DROP TABLE IF EXISTS `updates`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!40101 SET character_set_client = utf8 */;
CREATE TABLE `updates` (
  `name` varchar(200) COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'filename with extension of the update.',
  `hash` char(40) COLLATE utf8mb4_unicode_ci DEFAULT '' COMMENT 'sha1 hash of the sql file.',
  `state` enum('RELEASED','ARCHIVED') COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'RELEASED' COMMENT 'defines if an update is released or archived.',
  `timestamp` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT 'timestamp when the query was applied.',
  `speed` int(10) unsigned NOT NULL DEFAULT '0' COMMENT 'time the query takes to apply in ms.',
  PRIMARY KEY (`name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='List of all applied updates in this database.';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Dumping data for table `updates`
--

LOCK TABLES `updates` WRITE;
/*!40000 ALTER TABLE `updates` DISABLE KEYS */;
INSERT INTO `updates` VALUES
 ('2024_09_06_00_characters_auctionbidders.sql','0A664457BB1880267C74A9CF49E79E195907B825','RELEASED','2024-09-07 02:20:26',69),
 ('2024_09_06_01_characters_auctionhouse_houseid.sql','F8682A431D50E54BDC4AC0E7DBED21AE8AAB6AD4','RELEASED','2024-09-07 02:41:38',1240);
/*!40000 ALTER TABLE `updates` ENABLE KEYS */;
UNLOCK TABLES;

--
-- Table structure for table `updates_include`
--

DROP TABLE IF EXISTS `updates_include`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!40101 SET character_set_client = utf8 */;
CREATE TABLE `updates_include` (
  `path` varchar(200) COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'directory to include. $ means relative to the source directory.',
  `state` enum('RELEASED','ARCHIVED') COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'RELEASED' COMMENT 'defines if the directory contains released or archived updates.',
  PRIMARY KEY (`path`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='List of directories where we want to include sql updates.';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Dumping data for table `updates_include`
--

LOCK TABLES `updates_include` WRITE;
/*!40000 ALTER TABLE `updates_include` DISABLE KEYS */;
INSERT INTO `updates_include` VALUES
 ('$/sql/archive/characters','ARCHIVED'),
 ('$/sql/updates/characters','RELEASED');
/*!40000 ALTER TABLE `updates_include` ENABLE KEYS */;
UNLOCK TABLES;

/*Table structure for table `warden_action` */

DROP TABLE IF EXISTS `warden_action`;

CREATE TABLE `warden_action` (
  `wardenId` smallint(5) unsigned NOT NULL,
  `action` tinyint(3) unsigned DEFAULT NULL,
  PRIMARY KEY (`wardenId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

/*Data for the table `warden_action` */

/*Table structure for table `worldstates` */

DROP TABLE IF EXISTS `worldstates`;

CREATE TABLE `worldstates` (
  `entry` int(10) unsigned NOT NULL DEFAULT '0',
  `value` int(10) unsigned NOT NULL DEFAULT '0',
  `comment` tinytext,
  PRIMARY KEY (`entry`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Variable Saves';

/*Data for the table `worldstates` */

INSERT INTO `worldstates`(`entry`,`value`,`comment`) VALUES 
(3781,9000000,NULL),
(3801,0,NULL),
(3802,1,NULL),
(20001,1636196400,'NextArenaPointDistributionTime'),
(20002,1636583941,'NextWeeklyQuestResetTime'),
(20003,1636196400,'NextBGRandomDailyResetTime'),
(20004,0,'cleaning_flags'),
(20006,1636196400,NULL),
(20007,1638334800,NULL),
(20008,291,NULL),
(20009,8,NULL),
(20050,4,NULL);
