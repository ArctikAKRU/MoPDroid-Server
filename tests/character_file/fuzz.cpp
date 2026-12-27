// Damages a made-up character file in many ways, with memory checks. Each
// damaged file has to be read or refused; nothing else may happen.
#include <fstream>
#include <iostream>
#include <iterator>
#include <random>

#include "../../contrib/android/companion/companion_character.hpp"

using namespace loa_character;

static std::string try_file(const std::string& text)
{
    try {
        const Dump dump = read_dump(text);
        Known known;
        for (uint32_t i = 0; i < 100; ++i)
            known.items.insert(i * 45), known.spells.insert(i * 7),
                known.maps.insert(i), known.achievements[i] = i;
        Target target;
        target.guid = 9000;
        target.account = 2;
        target.name = "Newname";
        target.first_item = target.first_pet = 5000;
        target.first_set = target.first_void = 700;
        Place place;
        adopt(dump, nullptr, nullptr, nullptr);
        const Character made = adopt(dump, &known, &target, &place);
        // What was read can be written and read again.
        const Dump again = read_dump(write_dump(made.rows));
        if (again.tables != made.rows)
            return "DIFFERENT";
        return "read";
    } catch (const Problem& problem) {
        return problem.code;
    }
}

int main(int argc, char** argv)
{
    if (argc != 4)
        return 2;
    std::ifstream in(argv[1], std::ios::binary);
    const std::string text((std::istreambuf_iterator<char>(in)), {});
    std::ifstream items(argv[3], std::ios::binary);
    const std::string table((std::istreambuf_iterator<char>(items)), {});
    if (read_item_names(table, {25, 38, 7}).size() != 2) {
        std::cout << "FUZZ_FAIL table\n";
        return 1;
    }
    const int rounds = std::atoi(argv[2]);
    std::map<std::string, size_t> results;
    if (try_file(text) != "read") {
        std::cout << "FUZZ_FAIL sound=" << try_file(text) << "\n";
        return 1;
    }
    std::mt19937 random(18414);
    static const char* pieces[] = {"'", "\\", "\n", "`", "(", ")", ";", ", ", "''",
        "\\'", "INSERT INTO `characters` VALUES ('1');", "NULL", "-", "99999999999",
        "\xff", "\xc3", "IMPORTANT NOTE: MOPDROID ", "DROP TABLE x;", "\r"};
    for (int i = 0; i < rounds; ++i) {
        std::string damaged = text;
        for (uint32_t k = random() % 3 + 1; k > 0 && !damaged.empty(); --k) {
            const size_t at = random() % damaged.size();
            switch (random() % 5) {
                case 0: damaged[at] = static_cast<char>(random()); break;
                case 1: damaged.resize(at); break;
                case 2: damaged.erase(at, random() % 200); break;
                case 3: damaged.insert(at, pieces[random() % std::size(pieces)]); break;
                default: damaged.insert(at, damaged.substr(at, random() % 400));
            }
        }
        const std::string result = try_file(damaged);
        if (result == "DIFFERENT" || result == "CHARACTER_INTERNAL") {
            std::cout << "FUZZ_FAIL round=" << i << " " << result << "\n";
            return 1;
        }
        ++results[result];
        // A table of the client with other numbers in its head, or cut.
        std::string other = table;
        for (uint32_t k = random() % 3 + 1; k > 0; --k)
            other[random() % (random() % 2 ? 48 : other.size())] =
                static_cast<char>(random() % 3 ? random() : 0xff);
        if (random() % 3 == 0)
            other.resize(random() % other.size());
        try {
            read_client_table(other, random() % 200);
            read_item_names(other, {25, 38, 7});
        } catch (const Problem&) {
        }
    }
    std::cout << "FUZZ_PASS rounds=" << rounds << " outcomes=" << results.size()
              << " read=" << results["read"] << "\n";
}
